package com.sh.engine.task.highlight;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson.JSON;
import org.slf4j.LoggerFactory;
import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.task.ComputeTaskWorkers;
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

    @Before public void setup() throws Exception {
        lifecycle = new HighlightTaskLifecycle(); queue = mock(HighlightTaskQueue.class); handler = mock(HighlightTaskHandler.class);
        Field root = TaskLocalFiles.class.getDeclaredField("root");
        root.setAccessible(true);
        root.set(files, temp.getRoot().toPath());
        when(queue.requests()).thenReturn(requests);
        set("queue", queue); set("handler", handler); set("localFiles", files);
        ComputeTaskWorkers workers = mock(ComputeTaskWorkers.class); when(workers.hasRegisteredWorkers()).thenReturn(true); set("workers", workers);
    }

    @After public void close() { lifecycle.close(); }

    @Test public void anotherBatchIsPreparedWhileFineEditingIsBlocked() throws Exception {
        HighlightJob first = job("a"), second = job("b");
        files.save(stage(first));
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(second.getJobId(), JSON.toJSONString(second)));
        CountDownLatch editing = new CountDownLatch(1), release = new CountDownLatch(1), accepted = new CountDownLatch(1);
        when(handler.handle(any())).thenAnswer(call -> {
            editing.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) { throw new AssertionError("Editing gate timed out"); }
            return HighlightReceipt.pending(first).finish(HighlightReceipt.Outcome.DELIVERED, "test");
        });
        when(handler.prepare(any())).thenAnswer(call -> {
            assertTrue(editing.await(3, TimeUnit.SECONDS));
            accepted.countDown();
            return stage(second);
        });
        try {
            tick();
            assertTrue(editing.await(3, TimeUnit.SECONDS)); assertTrue(accepted.await(3, TimeUnit.SECONDS));
            verify(handler).prepare(argThat(job -> second.getJobId().equals(job.getJobId())));
            verify(queue, never()).complete(any());
        } finally { release.countDown(); }
        await("processing");
        await("receiving");
        report();
        verify(queue).complete(argThat(job -> first.getJobId().equals(job.getJobId())));
    }

    @Test public void failedFineTaskDoesNotStopTheNextPreparedTask() throws Exception {
        HighlightJob first = job("a"), second = job("b");
        files.save(stage(first));
        files.save(stage(second));
        when(handler.handle(any())).thenAnswer(call -> {
            HighlightReceipt job = call.getArgument(0);
            if (first.getJobId().equals(job.getJobId())) { throw new IOException("Injected fine failure"); }
            return HighlightReceipt.pending(second).finish(HighlightReceipt.Outcome.DELIVERED, "test");
        });
        tick();
        await("processing");
        await("receiving");
        report();
        verify(handler, times(2)).handle(any());
        verify(queue).complete(argThat(job -> second.getJobId().equals(job.getJobId())));
        verify(queue, never()).complete(argThat(job -> first.getJobId().equals(job.getJobId())));
    }

    @Test public void confirmedInputIsNotAcknowledgedAgainWhileEditing() throws Exception {
        HighlightJob job = job("c");
        files.save(stage(job));
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(job.getJobId(), JSON.toJSONString(job)));
        when(handler.handle(any())).thenReturn(HighlightReceipt.pending(job).finish(HighlightReceipt.Outcome.DELIVERED, "ok"));
        tick();
        await("receiving");
        await("processing");
        verify(queue, never()).confirmTakeover(any());
        verify(handler, never()).prepare(any());
        verify(handler).handle(any());
        verify(requests).remove(job.getJobId(), JSON.toJSONString(job));
        tick();
        await("receiving");
        await("processing");
        verify(handler, never()).prepare(any());
        verify(handler, times(1)).handle(any());
    }

    private HighlightReceipt stage(HighlightJob job) throws IOException {
        HighlightReceipt task = HighlightReceipt.pending(job);
        FileStoreUtil.saveAtomically(files.intake(job.getJobId()).toFile(), task);
        return task;
    }

    private HighlightJob job(String digit) {
        HighlightJob job = new HighlightJob(); job.setJobId(String.join("", Collections.nCopies(64, digit)));
        job.setProducerId("test"); job.setRecordedAt("2026-12-12-00-00-00"); return job;
    }

    @Test public void unconfirmedReceiptIsInvisibleAndCannotSupersedeAnotherIdentity() throws Exception {
        HighlightJob job = job("f");
        HighlightReceipt task = stage(job);
        assertTrue(files.pending().isEmpty());
        assertFalse(files.received(job.getJobId()));
        files.save(task);
        task.setJobId(job("a").getJobId());
        FileStoreUtil.saveAtomically(files.pending().get(0).toFile(), task);
        tick();
        await("processing");
        verify(handler, never()).handle(any());
        verify(queue, never()).complete(any());
        assertEquals(1, files.pending().size());
    }

    @Test public void blockedReceiptDoesNotDelayAnotherEdit() throws Exception {
        HighlightJob completed = job("c"), next = job("d");
        files.save(HighlightReceipt.pending(completed).finish(HighlightReceipt.Outcome.DELIVERED, "ok"));
        files.save(stage(next));
        CountDownLatch sending = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> {
            sending.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(queue).complete(any());
        when(handler.handle(any())).thenAnswer(call -> {
            assertTrue(sending.await(3, TimeUnit.SECONDS));
            return HighlightReceipt.pending(next).finish(HighlightReceipt.Outcome.DELIVERED, "ok");
        });
        try {
            tick();
            await("processing");
            verify(handler).handle(argThat(task -> next.getJobId().equals(task.getJobId())));
            assertEquals(2, files.pending().size());
        } finally { release.countDown(); }
        await("receiving");
    }

    @Test public void resultFailureAcrossRestartNeverRepeatsLocalWork() throws Exception {
        HighlightJob job = job("d");
        files.save(stage(job));
        when(requests.readAllMap()).thenThrow(new IllegalStateException("Redis offline"));
        when(handler.handle(any())).thenReturn(HighlightReceipt.pending(job).finish(HighlightReceipt.Outcome.NO_HIGHLIGHT, "empty"));
        doThrow(new IllegalStateException("Redis offline")).doNothing().when(queue).complete(any());
        Method process = HighlightTaskLifecycle.class.getDeclaredMethod("process", boolean.class);
        process.setAccessible(true);
        process.invoke(lifecycle, false);
        verify(queue, never()).complete(any());
        report();
        assertEquals(1, files.pending().size());
        lifecycle.close();
        lifecycle = new HighlightTaskLifecycle();
        set("queue", queue);
        set("handler", handler);
        set("localFiles", files);
        set("workers", mock(ComputeTaskWorkers.class));
        tick();
        await("processing");
        verify(handler, times(1)).handle(any());
        await("receiving");
        verify(queue, times(2)).complete(argThat(result -> result.getOutcome() == HighlightReceipt.Outcome.NO_HIGHLIGHT));
        assertTrue(files.pending().isEmpty());
        assertTrue(files.received(job.getJobId()));
    }

    @Test public void interruptedRequestRemovalReplaysOnlyRemovalOnNextPoll() throws Exception {
        HighlightJob job = job("b");
        String payload = JSON.toJSONString(job);
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(job.getJobId(), payload));
        when(requests.remove(job.getJobId(), payload)).thenThrow(new IllegalStateException("Lost response")).thenReturn(true);
        when(handler.prepare(any())).thenAnswer(call -> stage(job));
        when(handler.handle(any())).thenReturn(HighlightReceipt.pending(job).finish(HighlightReceipt.Outcome.DELIVERED, "ok"));
        tick();
        await("receiving");
        await("processing");
        tick();
        await("receiving");
        await("processing");
        await("receiving");
        report();
        verify(requests, times(2)).remove(job.getJobId(), payload);
        verify(handler, times(1)).prepare(any());
        verify(handler, times(1)).handle(any());
        verify(queue, times(1)).complete(any());
    }

    @Test public void malformedRequestCannotLogDownloadCredentials() throws Exception {
        String id = job("e").getJobId();
        String malformed = "{\"candidates\":[{\"video\":{\"uposAuth\":\"private-fixture\",!]";
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(id, malformed));
        Logger logger = (Logger) LoggerFactory.getLogger(HighlightTaskLifecycle.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            tick();
            await("receiving");
            await("processing");
            verify(requests, never()).remove(any(), any());
            assertEquals(1, appender.list.size());
            ILoggingEvent event = appender.list.get(0);
            assertTrue(event.getFormattedMessage().contains(id));
            assertFalse(event.getFormattedMessage().contains("private-fixture"));
            if (event.getThrowableProxy() != null) {
                assertFalse(ThrowableProxyUtil.asString(event.getThrowableProxy()).contains("private-fixture"));
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test public void failedIntakeKeepsRequestAndNeverStartsEditing() throws Exception {
        HighlightJob job = job("e");
        when(requests.readAllMap()).thenReturn(Collections.singletonMap(job.getJobId(), JSON.toJSONString(job)));
        when(handler.prepare(any())).thenThrow(new IOException("Failed confirmation"));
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

    private void report() throws Exception {
        Method method = HighlightTaskLifecycle.class.getDeclaredMethod("process", boolean.class);
        method.setAccessible(true);
        method.invoke(lifecycle, true);
    }

    private void tick() throws Exception {
        Method method = HighlightTaskLifecycle.class.getDeclaredMethod("tick"); method.setAccessible(true); method.invoke(lifecycle);
    }
}
