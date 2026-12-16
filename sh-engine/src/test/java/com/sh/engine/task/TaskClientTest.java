package com.sh.engine.task;

import cn.hutool.extra.spring.SpringUtil;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.junit.Test;
import org.redisson.api.RExecutorFuture;
import org.redisson.api.RPermitExpirableSemaphore;
import org.redisson.api.RScheduledExecutorService;
import org.redisson.api.RedissonClient;
import org.redisson.executor.RedissonExecutorFuture;

import java.io.Serializable;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class TaskClientTest {
    private TaskClient client(String mode) {
        RedissonClient redis = mock(RedissonClient.class);
        when(redis.getExecutorService(anyString())).thenReturn(mock(RScheduledExecutorService.class));
        Environment environment = mock(Environment.class);
        when(environment.getProperty("streammove.mode", String.class)).thenReturn(mode);
        ApplicationContext previous = SpringUtil.getApplicationContext();
        ApplicationContext context = mock(ApplicationContext.class);
        when(context.getEnvironment()).thenReturn(environment);
        try {
            new SpringUtil().setApplicationContext(context);
            return TaskTestObjects.client(redis);
        } finally {
            new SpringUtil().setApplicationContext(previous);
        }
    }

    @Test
    public void timeoutOnlyEndsItsOwnWaitAndResultCanStillArrive() throws Exception {
        TaskClient client = client("driver");
        CompletableFuture<String> original = new CompletableFuture<>();
        RExecutorFuture<String> task = new RedissonExecutorFuture<>(original, "task-id");
        try { client.result(task, Duration.ofMillis(20)); fail("timeout expected"); }
        catch (TimeoutException expected) { assertFalse(original.isDone()); }
        original.complete("result");
        assertEquals("result", client.result(task));
    }

    @Test
    public void interruptedWaitDoesNotCancelUnderlyingTask() throws Exception {
        CompletableFuture<String> original = new CompletableFuture<>();
        TaskClient client = client("driver");
        Thread.currentThread().interrupt();
        try {
            client.result(new RedissonExecutorFuture<>(original, "id"), Duration.ofSeconds(1));
            fail("interrupt expected");
        } catch (InterruptedException expected) {
            assertFalse(original.isDone());
        } finally { Thread.interrupted(); }
    }

    @Test
    public void taskModeCannotRecursivelySubmit() {
        try { client("task").submit(TaskType.OCR, new ValueTask()); fail("submission allowed"); }
        catch (IllegalStateException expected) { }
    }

    @Test
    public void invalidWaitDoesNotStartWaiting() throws Exception {
        try {
            client("driver").result(new RedissonExecutorFuture<>(new CompletableFuture<>(), "id"), Duration.ZERO);
            fail("invalid timeout accepted");
        } catch (IllegalArgumentException expected) { }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void completionReleasesCapacityWithoutBlockingTheRedisCallbackThread() throws Exception {
        TaskClient client = client("driver");
        CompletableFuture<String> completion = new CompletableFuture<>();
        RExecutorFuture<String> submitted = new RedissonExecutorFuture<>(completion, "release-test");
        when(client.executor(TaskType.OCR).submitAsync(any(Callable.class), anyLong(), any(TimeUnit.class))).thenReturn(submitted);
        Field field = TaskClient.class.getDeclaredField("admission");
        field.setAccessible(true);
        RPermitExpirableSemaphore permits =
                ((Map<TaskType, RPermitExpirableSemaphore>) field.get(client)).get(TaskType.OCR);
        client.submit(TaskType.OCR, new ValueTask());
        completion.complete("done");
        verify(permits).tryReleaseAsync("test-permit");
        verify(permits, never()).tryRelease(anyString());
    }

    public static class ValueTask implements Callable<String>, Serializable {
        @Override public String call() { return "value"; }
    }
}
