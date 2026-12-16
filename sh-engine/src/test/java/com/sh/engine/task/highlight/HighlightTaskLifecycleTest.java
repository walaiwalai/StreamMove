package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.engine.task.ComputeTaskWorkers;
import org.junit.*;
import org.redisson.api.stream.StreamMessageId;
import java.io.IOException;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class HighlightTaskLifecycleTest {
    private HighlightTaskLifecycle lifecycle;
    private HighlightTaskQueue queue;
    private HighlightTaskHandler handler;

    @Before public void setup() throws Exception {
        lifecycle = new HighlightTaskLifecycle(); queue = mock(HighlightTaskQueue.class); handler = mock(HighlightTaskHandler.class);
        set("queue", queue); set("handler", handler); set("localFiles", mock(TaskLocalFiles.class));
        ComputeTaskWorkers workers = mock(ComputeTaskWorkers.class); when(workers.hasRegisteredWorkers()).thenReturn(true); set("workers", workers);
    }

    @After public void close() { lifecycle.close(); }

    @Test public void anotherBatchIsPreparedWhileFineEditingIsBlocked() throws Exception {
        HighlightJob first = job("a"), second = job("b");
        when(queue.pending()).thenReturn(entries(1, first, second));
        CountDownLatch editing = new CountDownLatch(1), release = new CountDownLatch(1), accepted = new CountDownLatch(1);
        when(handler.handle(any())).thenAnswer(call -> {
            editing.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) { throw new AssertionError("Editing gate timed out"); }
            return HighlightReceipt.of(first, HighlightReceipt.Outcome.DELIVERED, "test");
        });
        when(handler.prepare(any())).thenAnswer(call -> { accepted.countDown(); return null; });
        try {
            tick();
            assertTrue(editing.await(3, TimeUnit.SECONDS)); assertTrue(accepted.await(3, TimeUnit.SECONDS));
            verify(handler).prepare(argThat(job -> second.getJobId().equals(job.getJobId())));
            verify(queue, never()).complete(any(), any());
        } finally { release.countDown(); }
        await("processing");
        verify(queue).complete(any(), argThat(job -> first.getJobId().equals(job.getJobId())));
    }

    @Test public void failedFineTaskDoesNotStopTheNextPreparedTask() throws Exception {
        HighlightJob first = job("a"), second = job("b");
        when(queue.pending()).thenReturn(entries(2, first, second));
        when(handler.handle(any())).thenAnswer(call -> {
            HighlightJob job = call.getArgument(0);
            if (first.getJobId().equals(job.getJobId())) { throw new IOException("Injected fine failure"); }
            return HighlightReceipt.of(job, HighlightReceipt.Outcome.DELIVERED, "test");
        });
        tick();
        await("processing");
        verify(handler, times(2)).handle(any());
        verify(queue).complete(any(), argThat(job -> second.getJobId().equals(job.getJobId())));
        verify(queue, never()).complete(any(), argThat(job -> first.getJobId().equals(job.getJobId())));
    }

    @Test public void confirmedInputIsNotAcknowledgedAgainWhileEditing() throws Exception {
        HighlightJob job = job("c");
        when(queue.pending()).thenReturn(entries(1, job));
        tick();
        await("receiving");
        await("processing");
        verify(queue, never()).confirmTakeover(any());
        verify(handler, never()).prepare(any());
        verify(handler).handle(any());
    }

    private HighlightJob job(String digit) {
        HighlightJob job = new HighlightJob(); job.setJobId(String.join("", Collections.nCopies(64, digit)));
        job.setProducerId("test"); job.setRecordedAt("2026-12-12-00-00-00"); return job;
    }

    private Map<StreamMessageId, Map<String, String>> entries(int accepted, HighlightJob... jobs) {
        Map<StreamMessageId, Map<String, String>> result = new LinkedHashMap<>();
        for (int i = 0; i < jobs.length; i++) {
            Map<String, String> fields = new HashMap<>();
            fields.put("jobId", jobs[i].getJobId());
            fields.put(i < accepted ? "accepted" : "job", JSON.toJSONString(jobs[i]));
            result.put(new StreamMessageId(i + 1, 0), fields);
        }
        return result;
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
