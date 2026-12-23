package com.sh.task.worker;

import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.model.storage.RecordingProgress.RecordingStatus;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.RecordingJobQueue;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson.JSON;
import org.slf4j.LoggerFactory;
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
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    private final RecordingTaskStorage files = new RecordingTaskStorage();
    private RecordingTaskScheduler scheduler;
    private RecordingJobQueue queue;
    private RecordingTaskProcessor processor;
    private final RecordingDownloader downloader = mock(RecordingDownloader.class);
    private final WeComBotNotifier messages = mock(WeComBotNotifier.class);

    private final Logger logger = (Logger) LoggerFactory.getLogger(RecordingTaskScheduler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @Before public void setup() throws Exception {
        appender.start();
        logger.addAppender(appender);
        scheduler = new RecordingTaskScheduler(); queue = mock(RecordingJobQueue.class); processor = spy(new RecordingTaskProcessor());
        for (String name : Arrays.asList("storage", "downloader")) {
            Field field = RecordingTaskProcessor.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(processor, name.equals("storage") ? files : downloader);
        }
        when(downloader.download(any(), any())).thenReturn(true);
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
        ready(first);
        when(queue.requests()).thenReturn(Collections.singletonMap(second.getJobId(), JSON.toJSONString(second)));
        CountDownLatch processing = new CountDownLatch(1), release = new CountDownLatch(1), accepted = new CountDownLatch(1);
        doAnswer(call -> {
            processing.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) { throw new AssertionError("Processing gate timed out"); }
            return finish(first, RecordingStatus.DELIVERED);
        }).when(processor).process(any());
        doAnswer(call -> {
            assertTrue(processing.await(3, TimeUnit.SECONDS));
            accepted.countDown();
            return RecordingStatus.READY;
        }).when(processor).prepare(any());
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
        ready(first);
        ready(second);
        doAnswer(call -> {
            RecordingJob job = call.getArgument(0);
            if (first.getJobId().equals(job.getJobId())) { throw new IOException("Injected processing failure"); }
            return finish(second, RecordingStatus.DELIVERED);
        }).when(processor).process(any());
        tick();
        await("processing");
        await("receiving");
        verify(processor, times(2)).process(any());
        verify(messages).sendText(contains(second.getJobId()));
        assertEquals(1, files.pending().size());
    }

    @Test public void replayedRequestDoesNotRepeatDownloadOrProcessing() throws Exception {
        RecordingJob job = job("c");
        ready(job);
        when(queue.requests()).thenReturn(Collections.singletonMap(job.getJobId(), JSON.toJSONString(job)));
        doAnswer(call -> finish(job, RecordingStatus.DELIVERED)).when(processor).process(any());
        tick();
        await("receiving");
        await("processing");
        verifyZeroInteractions(downloader);
        verify(processor).process(any());
        verify(queue).remove(job.getJobId());
        tick();
        await("receiving");
        await("processing");
        verifyZeroInteractions(downloader);
        verify(processor, times(1)).process(any());
    }

    private RecordingJob job(String digit) {
        RecordingJob job = RecordingTaskFixture.job();
        job.setJobId(String.join("", Collections.nCopies(64, digit)));
        job.setStreamerName("tester-" + digit);
        return job;
    }

    private void ready(RecordingJob job) throws IOException {
        RecordingProgress progress = files.begin(job);
        progress.setAcceptedAt(System.currentTimeMillis());
        progress.setRecordingStatus(RecordingStatus.READY);
        progress.writeSelfToFile(files.directory(job).toString());
    }

    private RecordingStatus finish(RecordingJob job, RecordingStatus outcome) throws IOException {
        RecordingProgress progress = files.load(job);
        progress.setRecordingStatus(outcome);
        progress.writeSelfToFile(files.directory(job).toString());
        return outcome;
    }

    @Test public void invalidLocalIdentityCannotStartProcessing() throws Exception {
        RecordingJob job = job("f");
        ready(job);
        RecordingProgress progress = files.load(job);
        progress.getRecordingJob().setStreamerName("other");
        progress.writeSelfToFile(files.directory(job).toString());
        tick();
        await("processing");
        verify(processor, never()).process(any());
        assertTrue(files.pending().isEmpty());
    }

    @Test public void redisAndNotificationFailuresCannotRepeatLocalWork() throws Exception {
        RecordingJob job = job("d");
        ready(job);
        when(queue.requests()).thenThrow(new IllegalStateException("Redis offline"));
        doAnswer(call -> finish(job, RecordingStatus.NO_HIGHLIGHT)).when(processor).process(any());
        doThrow(new IllegalStateException("Offline")).when(messages).sendText(anyString());
        for (int poll = 0; poll < 2; poll++) {
            tick();
            await("processing");
            await("receiving");
        }
        verify(processor).process(any());
        verify(messages).sendText(anyString());
        assertTrue(files.pending().isEmpty());
        assertEquals(RecordingStatus.NO_HIGHLIGHT, files.load(job).getRecordingStatus());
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
        doAnswer(call -> finish(job, RecordingStatus.DELIVERED)).when(processor).process(any());
        tick();
        await("receiving");
        await("processing");
        tick();
        await("receiving");
        await("processing");
        verify(queue, times(2)).remove(job.getJobId());
        verify(downloader, times(1)).download(any(), any());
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
        when(downloader.download(any(), any())).thenReturn(false);
        tick();
        await("receiving");
        await("processing");
        assertEquals(RecordingStatus.INPUT_LOST, files.load(next).getRecordingStatus());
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
        ready(job);
        doAnswer(call -> finish(job, RecordingStatus.INPUT_LOST)).when(processor).process(any());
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
        doThrow(new IOException("Disk full")).when(processor).prepare(any());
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
