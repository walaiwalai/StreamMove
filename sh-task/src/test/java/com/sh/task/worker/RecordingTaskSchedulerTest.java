package com.sh.task.worker;

import com.sh.task.model.RecordingTaskState;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.RecordingJobQueue;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson.JSON;
import org.slf4j.LoggerFactory;
import com.sh.common.utils.FileStoreUtil;
import com.sh.common.service.WeComBotNotifier;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class RecordingTaskSchedulerTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final RecordingTaskStorage files = new RecordingTaskStorage();
    private RecordingTaskScheduler scheduler;
    private RecordingJobQueue queue;
    private RecordingTaskProcessor processor;
    private final WeComBotNotifier messages = mock(WeComBotNotifier.class);

    private final Logger logger = (Logger) LoggerFactory.getLogger(RecordingTaskScheduler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @Before public void setup() throws Exception {
        appender.start();
        logger.addAppender(appender);
        scheduler = new RecordingTaskScheduler(); queue = mock(RecordingJobQueue.class); processor = mock(RecordingTaskProcessor.class);
        Field root = RecordingTaskStorage.class.getDeclaredField("root");
        root.setAccessible(true);
        root.set(files, temp.getRoot().toPath());
        set("messages", messages);
        set("queue", queue); set("processor", processor); set("storage", files);
    }

    @After public void close() {
        logger.detachAppender(appender);
        appender.stop();
        scheduler.close();
    }

    @Test public void anotherBatchIsPreparedWhileProcessingIsBlocked() throws Exception {
        RecordingJob first = job("a"), second = job("b");
        files.save(RecordingTaskState.pending(first));
        when(queue.requests()).thenReturn(Collections.singletonMap(second.getJobId(), JSON.toJSONString(second)));
        CountDownLatch processing = new CountDownLatch(1), release = new CountDownLatch(1), accepted = new CountDownLatch(1);
        when(processor.process(any())).thenAnswer(call -> {
            processing.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) { throw new AssertionError("Processing gate timed out"); }
            return RecordingTaskState.pending(first).finish(RecordingTaskState.Outcome.DELIVERED, "test");
        });
        when(processor.prepare(any())).thenAnswer(call -> {
            assertTrue(processing.await(3, TimeUnit.SECONDS));
            accepted.countDown();
            return RecordingTaskState.pending(second);
        });
        try {
            tick();
            verify(queue).heartbeat();
            assertTrue(processing.await(3, TimeUnit.SECONDS)); assertTrue(accepted.await(3, TimeUnit.SECONDS));
            verify(processor).prepare(argThat(job -> second.getJobId().equals(job.getJobId())));
        } finally { release.countDown(); }
        await("processing");
        await("receiving");
        verify(messages).sendText("整场录像任务 " + first.getJobId() + ": DELIVERED");
    }

    @Test public void failedRecordingTaskDoesNotStopTheNextPreparedTask() throws Exception {
        RecordingJob first = job("a"), second = job("b");
        files.save(RecordingTaskState.pending(first));
        files.save(RecordingTaskState.pending(second));
        when(processor.process(any())).thenAnswer(call -> {
            RecordingTaskState job = call.getArgument(0);
            if (first.getJobId().equals(job.getJobId())) { throw new IOException("Injected processing failure"); }
            return RecordingTaskState.pending(second).finish(RecordingTaskState.Outcome.DELIVERED, "test");
        });
        tick();
        await("processing");
        await("receiving");
        verify(processor, times(2)).process(any());
        verify(messages).sendText(contains(second.getJobId()));
        assertEquals(1, files.pending().size());
    }

    @Test public void replayedRequestDoesNotRepeatDownloadOrProcessing() throws Exception {
        RecordingJob job = job("c");
        files.save(RecordingTaskState.pending(job));
        when(queue.requests()).thenReturn(Collections.singletonMap(job.getJobId(), JSON.toJSONString(job)));
        when(processor.process(any())).thenReturn(RecordingTaskState.pending(job).finish(RecordingTaskState.Outcome.DELIVERED, "ok"));
        tick();
        await("receiving");
        await("processing");
        verify(processor, never()).prepare(any());
        verify(processor).process(any());
        verify(queue).remove(job.getJobId());
        tick();
        await("receiving");
        await("processing");
        verify(processor, never()).prepare(any());
        verify(processor, times(1)).process(any());
    }

    private RecordingJob job(String digit) {
        RecordingJob job = new RecordingJob(); job.setJobId(String.join("", Collections.nCopies(64, digit)));
        job.setStreamerName("tester"); job.setRecordedAt("2026-12-12-00-00-00"); return job;
    }

    @Test public void invalidLocalIdentityCannotStartProcessing() throws Exception {
        RecordingJob job = job("f");
        RecordingTaskState task = RecordingTaskState.pending(job);
        assertTrue(files.pending().isEmpty());
        assertFalse(files.received(job.getJobId()));
        files.save(task);
        task.setJobId(job("a").getJobId());
        FileStoreUtil.saveAtomically(files.pending().get(0).toFile(), task);
        tick();
        await("processing");
        verify(processor, never()).process(any());
        assertEquals(1, files.pending().size());
    }

    @Test public void redisAndNotificationFailuresCannotRepeatLocalWork() throws Exception {
        RecordingJob job = job("d");
        files.save(RecordingTaskState.pending(job));
        when(queue.requests()).thenThrow(new IllegalStateException("Redis offline"));
        when(processor.process(any())).thenReturn(RecordingTaskState.pending(job).finish(RecordingTaskState.Outcome.NO_HIGHLIGHT, "empty"));
        doThrow(new IllegalStateException("Offline")).when(messages).sendText(anyString());
        for (int poll = 0; poll < 2; poll++) {
            tick();
            await("processing");
            await("receiving");
        }
        verify(processor).process(any());
        verify(messages).sendText(anyString());
        assertTrue(files.pending().isEmpty());
        assertTrue(files.received(job.getJobId()));
        assertTrue(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(job.getJobId()) && line.contains("NO_HIGHLIGHT")));
        assertFalse(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(job.getJobId()) && line.contains("Compute task failed")));
    }

    @Test public void interruptedRequestRemovalReplaysOnlyRemovalOnNextPoll() throws Exception {
        RecordingJob job = job("b");
        String payload = JSON.toJSONString(job);
        when(queue.requests()).thenReturn(Collections.singletonMap(job.getJobId(), payload));
        doThrow(new IllegalStateException("Lost response")).doNothing().when(queue).remove(job.getJobId());
        when(processor.prepare(any())).thenAnswer(call -> RecordingTaskState.pending(job));
        when(processor.process(any())).thenReturn(RecordingTaskState.pending(job).finish(RecordingTaskState.Outcome.DELIVERED, "ok"));
        tick();
        await("receiving");
        await("processing");
        tick();
        await("receiving");
        await("processing");
        verify(queue, times(2)).remove(job.getJobId());
        verify(processor, times(1)).prepare(any());
        verify(processor, times(1)).process(any());
    }

    @Test public void malformedRequestCannotLogDownloadCredentials() throws Exception {
        String id = job("e").getJobId();
        String malformed = "{\"candidates\":[{\"video\":{\"uposAuth\":\"private-fixture\",!]";
        when(queue.requests()).thenReturn(Collections.singletonMap(id, malformed));
        tick();
        await("receiving");
        await("processing");
        verify(queue).remove(id);
        assertEquals(1, appender.list.size());
        ILoggingEvent event = appender.list.get(0);
        assertTrue(event.getFormattedMessage().contains(id));
        assertTrue(event.getFormattedMessage().contains("type: RECORDING_DOWNLOAD"));
        assertTrue(event.getFormattedMessage().contains("executionMillis:"));
        assertFalse(event.getFormattedMessage().contains("private-fixture"));
        if (event.getThrowableProxy() != null) {
            assertFalse(ThrowableProxyUtil.asString(event.getThrowableProxy()).contains("private-fixture"));
        }
    }

    @Test public void failedRemovalOfMalformedRequestCannotBlockOrExposeTheFollowingDownload() throws Exception {
        String id = job("e").getJobId();
        RecordingJob next = job("c");
        Map<String, String> pending = new LinkedHashMap<>();
        pending.put(id, "{");
        pending.put(next.getJobId(), JSON.toJSONString(next));
        when(queue.requests()).thenReturn(pending);
        doThrow(new IllegalStateException("private-fixture")).when(queue).remove(id);
        when(processor.prepare(any())).thenReturn(RecordingTaskState.pending(next)
                .finish(RecordingTaskState.Outcome.INPUT_LOST, "Expired"));
        tick();
        await("receiving");
        await("processing");
        assertTrue(files.received(next.getJobId()));
        assertTrue(files.pending().isEmpty());
        verify(queue).remove(next.getJobId());
        for (ILoggingEvent event : appender.list) {
            assertFalse(event.getFormattedMessage().contains("private-fixture"));
            if (event.getThrowableProxy() != null) {
                assertFalse(ThrowableProxyUtil.asString(event.getThrowableProxy()).contains("private-fixture"));
            }
        }
        assertTrue(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(next.getJobId()) && line.contains("INPUT_LOST")
                        && line.contains("RECORDING_DOWNLOAD") && !line.contains("succeeded")));
    }

    @Test public void lostLocalInputIsNotReportedAsSuccessfulProcessing() throws Exception {
        RecordingJob job = job("f");
        files.save(RecordingTaskState.pending(job));
        when(processor.process(any())).thenReturn(RecordingTaskState.pending(job)
                .finish(RecordingTaskState.Outcome.INPUT_LOST, "Missing local video"));
        tick();
        await("processing");
        await("receiving");
        assertTrue(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(job.getJobId()) && line.contains("INPUT_LOST")
                        && line.contains("type: RECORDING,") && !line.contains("succeeded")));
    }

    @Test public void failedIntakeKeepsRequestAndNeverStartsProcessing() throws Exception {
        RecordingJob job = job("e");
        when(queue.requests()).thenReturn(Collections.singletonMap(job.getJobId(), JSON.toJSONString(job)));
        when(processor.prepare(any())).thenThrow(new IOException("Disk full"));
        tick();
        await("receiving");
        await("processing");
        assertTrue(files.pending().isEmpty());
        verify(queue, never()).remove(any());
        verify(processor, never()).process(any());
    }

    private void set(String name, Object value) throws Exception {
        Field field = RecordingTaskScheduler.class.getDeclaredField(name); field.setAccessible(true); field.set(scheduler, value);
    }

    private void await(String worker) throws Exception {
        Field field = RecordingTaskScheduler.class.getDeclaredField(worker);
        field.setAccessible(true);
        ((Future<?>) field.get(scheduler)).get(3, TimeUnit.SECONDS);
    }

    private void tick() throws Exception {
        Method method = RecordingTaskScheduler.class.getDeclaredMethod("tick"); method.setAccessible(true); method.invoke(scheduler);
    }
}
