package com.sh.engine.task.highlight;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson.JSON;
import org.slf4j.LoggerFactory;
import com.sh.config.utils.FileStoreUtil;
import com.sh.message.service.MsgSendService;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.redisson.api.RMap;
import java.io.IOException;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class HighlightTaskLifecycleTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final TaskLocalFiles files = new TaskLocalFiles();
    private final RMap<String, String> requests = mock(RMap.class);
    private HighlightTaskLifecycle lifecycle;
    private HighlightTaskQueue queue;
    private HighlightTaskHandler handler;
    private final MsgSendService messages = mock(MsgSendService.class);

    private final Logger logger = (Logger) LoggerFactory.getLogger(HighlightTaskLifecycle.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @Before public void setup() throws Exception {
        appender.start();
        logger.addAppender(appender);
        lifecycle = new HighlightTaskLifecycle(); queue = mock(HighlightTaskQueue.class); handler = mock(HighlightTaskHandler.class);
        Field root = TaskLocalFiles.class.getDeclaredField("root");
        root.setAccessible(true);
        root.set(files, temp.getRoot().toPath());
        when(queue.requests()).thenReturn(requests);
        set("messages", messages);
        set("queue", queue); set("handler", handler); set("localFiles", files);
    }

    @After public void close() {
        logger.detachAppender(appender);
        appender.stop();
        lifecycle.close();
    }

    @Test public void anotherBatchIsPreparedWhileFineEditingIsBlocked() throws Exception {
        HighlightJob first = job("a"), second = job("b");
        files.save(LocalHighlightTask.pending(first));
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(second.getJobId(), JSON.toJSONString(second)));
        CountDownLatch editing = new CountDownLatch(1), release = new CountDownLatch(1), accepted = new CountDownLatch(1);
        when(handler.handle(any())).thenAnswer(call -> {
            editing.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) { throw new AssertionError("Editing gate timed out"); }
            return LocalHighlightTask.pending(first).finish(LocalHighlightTask.Outcome.DELIVERED, "test");
        });
        when(handler.prepare(any())).thenAnswer(call -> {
            assertTrue(editing.await(3, TimeUnit.SECONDS));
            accepted.countDown();
            return LocalHighlightTask.pending(second);
        });
        try {
            tick();
            verify(queue).heartbeat();
            assertTrue(editing.await(3, TimeUnit.SECONDS)); assertTrue(accepted.await(3, TimeUnit.SECONDS));
            verify(handler).prepare(argThat(job -> second.getJobId().equals(job.getJobId())));
        } finally { release.countDown(); }
        await("processing");
        await("receiving");
        verify(messages).sendText(contains(first.getJobId()));
    }

    @Test public void failedFineTaskDoesNotStopTheNextPreparedTask() throws Exception {
        HighlightJob first = job("a"), second = job("b");
        files.save(LocalHighlightTask.pending(first));
        files.save(LocalHighlightTask.pending(second));
        when(handler.handle(any())).thenAnswer(call -> {
            LocalHighlightTask job = call.getArgument(0);
            if (first.getJobId().equals(job.getJobId())) { throw new IOException("Injected fine failure"); }
            return LocalHighlightTask.pending(second).finish(LocalHighlightTask.Outcome.DELIVERED, "test");
        });
        tick();
        await("processing");
        await("receiving");
        verify(handler, times(2)).handle(any());
        verify(messages).sendText(contains(second.getJobId()));
        assertEquals(1, files.pending().size());
    }

    @Test public void replayedRequestDoesNotRepeatDownloadOrEditing() throws Exception {
        HighlightJob job = job("c");
        files.save(LocalHighlightTask.pending(job));
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(job.getJobId(), JSON.toJSONString(job)));
        when(handler.handle(any())).thenReturn(LocalHighlightTask.pending(job).finish(LocalHighlightTask.Outcome.DELIVERED, "ok"));
        tick();
        await("receiving");
        await("processing");
        verify(handler, never()).prepare(any());
        verify(handler).handle(any());
        verify(requests).remove(job.getJobId(), JSON.toJSONString(job));
        tick();
        await("receiving");
        await("processing");
        verify(handler, never()).prepare(any());
        verify(handler, times(1)).handle(any());
    }

    private HighlightJob job(String digit) {
        HighlightJob job = new HighlightJob(); job.setJobId(String.join("", Collections.nCopies(64, digit)));
        job.setStreamerName("tester"); job.setRecordedAt("2026-12-12-00-00-00"); return job;
    }

    @Test public void invalidLocalIdentityCannotStartEditing() throws Exception {
        HighlightJob job = job("f");
        LocalHighlightTask task = LocalHighlightTask.pending(job);
        assertTrue(files.pending().isEmpty());
        assertFalse(files.received(job.getJobId()));
        files.save(task);
        task.setJobId(job("a").getJobId());
        FileStoreUtil.saveAtomically(files.pending().get(0).toFile(), task);
        tick();
        await("processing");
        verify(handler, never()).handle(any());
        assertEquals(1, files.pending().size());
    }

    @Test public void redisAndNotificationFailuresCannotRepeatLocalWork() throws Exception {
        HighlightJob job = job("d");
        files.save(LocalHighlightTask.pending(job));
        when(requests.readAllMap()).thenThrow(new IllegalStateException("Redis offline"));
        when(handler.handle(any())).thenReturn(LocalHighlightTask.pending(job).finish(LocalHighlightTask.Outcome.NO_HIGHLIGHT, "empty"));
        doThrow(new IllegalStateException("Offline")).when(messages).sendText(anyString());
        for (int poll = 0; poll < 2; poll++) {
            tick();
            await("processing");
            await("receiving");
        }
        verify(handler).handle(any());
        verify(messages).sendText(anyString());
        assertTrue(files.pending().isEmpty());
        assertTrue(files.received(job.getJobId()));
        assertTrue(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(job.getJobId()) && line.contains("NO_HIGHLIGHT")));
        assertFalse(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(job.getJobId()) && line.contains("Compute task failed")));
    }

    @Test public void interruptedRequestRemovalReplaysOnlyRemovalOnNextPoll() throws Exception {
        HighlightJob job = job("b");
        String payload = JSON.toJSONString(job);
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(job.getJobId(), payload));
        when(requests.remove(job.getJobId(), payload)).thenThrow(new IllegalStateException("Lost response")).thenReturn(true);
        when(handler.prepare(any())).thenAnswer(call -> LocalHighlightTask.pending(job));
        when(handler.handle(any())).thenReturn(LocalHighlightTask.pending(job).finish(LocalHighlightTask.Outcome.DELIVERED, "ok"));
        tick();
        await("receiving");
        await("processing");
        tick();
        await("receiving");
        await("processing");
        verify(requests, times(2)).remove(job.getJobId(), payload);
        verify(handler, times(1)).prepare(any());
        verify(handler, times(1)).handle(any());
    }

    @Test public void malformedRequestCannotLogDownloadCredentials() throws Exception {
        String id = job("e").getJobId();
        String malformed = "{\"candidates\":[{\"video\":{\"uposAuth\":\"private-fixture\",!]";
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(id, malformed));
        tick();
        await("receiving");
        await("processing");
        verify(requests).remove(id, malformed);
        assertEquals(1, appender.list.size());
        ILoggingEvent event = appender.list.get(0);
        assertTrue(event.getFormattedMessage().contains(id));
        assertTrue(event.getFormattedMessage().contains("type: HIGHLIGHT_DOWNLOAD"));
        assertTrue(event.getFormattedMessage().contains("executionMillis:"));
        assertFalse(event.getFormattedMessage().contains("private-fixture"));
        if (event.getThrowableProxy() != null) {
            assertFalse(ThrowableProxyUtil.asString(event.getThrowableProxy()).contains("private-fixture"));
        }
    }

    @Test public void failedRemovalOfMalformedRequestCannotBlockOrExposeTheFollowingDownload() throws Exception {
        String id = job("e").getJobId();
        HighlightJob next = job("c");
        Map<String, String> pending = new LinkedHashMap<>();
        pending.put(id, "{");
        pending.put(next.getJobId(), JSON.toJSONString(next));
        when(requests.readAllMap()).thenReturn(pending);
        when(requests.remove(id, "{")).thenThrow(new IllegalStateException("private-fixture"));
        when(handler.prepare(any())).thenReturn(LocalHighlightTask.pending(next)
                .finish(LocalHighlightTask.Outcome.INPUT_LOST, "Expired"));
        tick();
        await("receiving");
        await("processing");
        assertTrue(files.received(next.getJobId()));
        assertTrue(files.pending().isEmpty());
        verify(requests).remove(next.getJobId(), pending.get(next.getJobId()));
        for (ILoggingEvent event : appender.list) {
            assertFalse(event.getFormattedMessage().contains("private-fixture"));
            if (event.getThrowableProxy() != null) {
                assertFalse(ThrowableProxyUtil.asString(event.getThrowableProxy()).contains("private-fixture"));
            }
        }
        assertTrue(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(next.getJobId()) && line.contains("INPUT_LOST")
                        && line.contains("HIGHLIGHT_DOWNLOAD") && !line.contains("succeeded")));
    }

    @Test public void lostLocalInputIsNotReportedAsSuccessfulEditing() throws Exception {
        HighlightJob job = job("f");
        files.save(LocalHighlightTask.pending(job));
        when(handler.handle(any())).thenReturn(LocalHighlightTask.pending(job)
                .finish(LocalHighlightTask.Outcome.INPUT_LOST, "Missing local video"));
        tick();
        await("processing");
        await("receiving");
        assertTrue(appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains(job.getJobId()) && line.contains("INPUT_LOST")
                        && line.contains("type: HIGHLIGHT,") && !line.contains("succeeded")));
    }

    @Test public void failedIntakeKeepsRequestAndNeverStartsEditing() throws Exception {
        HighlightJob job = job("e");
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(job.getJobId(), JSON.toJSONString(job)));
        when(handler.prepare(any())).thenThrow(new IOException("Disk full"));
        tick();
        await("receiving");
        await("processing");
        assertTrue(files.pending().isEmpty());
        verify(requests, never()).remove(any(), any());
        verify(handler, never()).handle(any());
    }

    private void set(String name, Object value) throws Exception {
        Field field = HighlightTaskLifecycle.class.getDeclaredField(name); field.setAccessible(true); field.set(lifecycle, value);
    }

    private void await(String worker) throws Exception {
        Field field = HighlightTaskLifecycle.class.getDeclaredField(worker);
        field.setAccessible(true);
        ((Future<?>) field.get(lifecycle)).get(3, TimeUnit.SECONDS);
    }

    private void tick() throws Exception {
        Method method = HighlightTaskLifecycle.class.getDeclaredMethod("tick"); method.setAccessible(true); method.invoke(lifecycle);
    }
}
