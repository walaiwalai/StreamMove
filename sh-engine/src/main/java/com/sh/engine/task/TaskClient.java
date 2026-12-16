package com.sh.engine.task;

import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.utils.EnvUtil;
import com.sh.config.utils.ExecutorPoolUtil;
import org.redisson.api.RExecutorFuture;
import org.redisson.api.RPermitExpirableSemaphore;
import org.redisson.api.RScheduledExecutorService;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.io.Serializable;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;
import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import lombok.extern.slf4j.Slf4j;

/** 只负责命名路由和等待；执行与结果传递交给 Redisson。 */
@Component
@Slf4j
public class TaskClient {
    private static final int CAPACITY_PER_WORKER = 4;
    private static final long LEASE_GRACE_SECONDS = 60;
    private final Map<TaskType, RPermitExpirableSemaphore> admission = new EnumMap<>(TaskType.class);
    private static final long QUEUE_TTL_SECONDS = 300;
    private static final long WAIT_TIMEOUT_SECONDS = 900;
    private boolean taskMode;
    @Resource
    private RedissonClient computeRedissonClient;
    private final Map<TaskType, RScheduledExecutorService> executors = new EnumMap<>(TaskType.class);

    /** 同一 Redis 上的 driver 共用 Mac，按计算类型区分队列。 */
    @PostConstruct
    private void init() {
        this.taskMode = EnvUtil.isTaskMode();
        for (TaskType type : TaskType.values()) {
            String name = "sm:compute:" + type.name().toLowerCase(Locale.ROOT);
            executors.put(type, computeRedissonClient.getExecutorService(name));
            RPermitExpirableSemaphore permits = computeRedissonClient.getPermitExpirableSemaphore(name + ":admission");
            permits.trySetPermits(type.getThreads() * CAPACITY_PER_WORKER);
            admission.put(type, permits);
        }
    }

    RScheduledExecutorService executor(TaskType type) {
        return Objects.requireNonNull(executors.get(Objects.requireNonNull(type, "type")), "executor");
    }

    boolean isTaskMode() {
        return taskMode;
    }

    public <R> RExecutorFuture<R> submit(TaskType type, Callable<R> task) {
        if (taskMode) {
            throw new IllegalStateException("Only driver mode submits compute tasks");
        }
        if (!(task instanceof Serializable)) {
            throw new IllegalArgumentException("Task must be Serializable");
        }
        RPermitExpirableSemaphore permits = admission.get(type);
        String permit;
        try {
            permit = permits.tryAcquire(0, QUEUE_TTL_SECONDS + type.getExecutionTimeoutSeconds() + LEASE_GRACE_SECONDS,
                    TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                    "Compute admission interrupted", error);
        }
        if (permit == null) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                    "Compute task capacity reached: " + type);
        }
        try {
            RExecutorFuture<R> submitted = executor(type).submitAsync(task, QUEUE_TTL_SECONDS, TimeUnit.SECONDS);
            submitted.whenComplete((result, error) -> release(permits, permit));
            return submitted;
        } catch (RuntimeException error) {
            release(permits, permit);
            throw error;
        }
    }

    /** 释放失败由有界租约兜底，不能覆盖已经取得的计算结果或原始提交错误。 */
    private void release(RPermitExpirableSemaphore permits, String permit) {
        try {
            permits.tryReleaseAsync(permit).whenComplete((released, error) -> {
                if (error != null) {
                    log.warn("Compute capacity release failed; lease will expire, errorType: {}", error.getClass().getName());
                }
            });
        } catch (RuntimeException error) {
            log.warn("Compute capacity release submission failed; lease will expire, errorType: {}", error.getClass().getName());
        }
    }

    public <R> CompletableFuture<R> resultAsync(RExecutorFuture<R> task, Duration waitTimeout) {
        Objects.requireNonNull(task, "task");
        long millis = Objects.requireNonNull(waitTimeout, "waitTimeout").toMillis();
        if (millis <= 0 || millis >= TimeUnit.HOURS.toMillis(1)) {
            throw new IllegalArgumentException("Wait timeout must be positive and below one hour");
        }
        CompletableFuture<R> waiting = new CompletableFuture<>();
        ScheduledFuture<?> timer = ExecutorPoolUtil.getFlushPool().schedule(
                () -> waiting.completeExceptionally(new TimeoutException("Compute task wait timed out")),
                millis, TimeUnit.MILLISECONDS);
        waiting.whenComplete((value, error) -> timer.cancel(false));
        task.whenComplete((value, error) -> {
            if (error == null) {
                waiting.complete(value);
            } else {
                waiting.completeExceptionally(error);
            }
        });
        return waiting;
    }

    public <R> CompletableFuture<R> resultAsync(RExecutorFuture<R> task) {
        return resultAsync(task, Duration.ofSeconds(WAIT_TIMEOUT_SECONDS));
    }

    public <R> R result(RExecutorFuture<R> task, Duration waitTimeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        CompletableFuture<R> waiting = resultAsync(task, waitTimeout);
        try {
            return waiting.get();
        } catch (InterruptedException error) {
            waiting.cancel(false);
            throw error;
        } catch (ExecutionException error) {
            if (error.getCause() instanceof TimeoutException) {
                throw (TimeoutException) error.getCause();
            }
            throw error;
        }
    }

    public <R> R result(RExecutorFuture<R> task)
            throws InterruptedException, ExecutionException, TimeoutException {
        return result(task, Duration.ofSeconds(WAIT_TIMEOUT_SECONDS));
    }
}
