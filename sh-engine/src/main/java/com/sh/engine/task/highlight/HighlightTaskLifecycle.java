package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sh.config.utils.ExecutorPoolUtil;
import com.sh.engine.task.ComputeTaskWorkers;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.stream.StreamMessageId;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** 接管与精剪各运行一个任务，仍由同一 Stream 和 FileStatus 恢复。 */
@Component
@ConditionalOnProperty(name = "streammove.mode", havingValue = "task")
@Slf4j
public class HighlightTaskLifecycle {
    private enum Stage { TAKEOVER, HIGHLIGHT }
    private static final int WORKER_COUNT = Stage.values().length;
    private static final int POLL_SECONDS = 10;
    @Resource private HighlightTaskQueue queue;
    @Resource private HighlightTaskHandler handler;
    @Resource private TaskLocalFiles localFiles;
    @Resource private ComputeTaskWorkers workers;
    private final ExecutorService tasks = new ThreadPoolExecutor(WORKER_COUNT, WORKER_COUNT, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(WORKER_COUNT), new ThreadFactoryBuilder().setNameFormat("highlight-task-%d").build(),
            new ThreadPoolExecutor.AbortPolicy());
    private ScheduledFuture<?> ticker;
    private volatile Future<?> receiving;
    private volatile Future<?> processing;

    /** 定时池只调度和刷新心跳，不执行下载、模型请求或编码。 */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        ticker = ExecutorPoolUtil.getFlushPool().scheduleWithFixedDelay(this::tick, 0, POLL_SECONDS, TimeUnit.SECONDS);
    }

    private void tick() {
        try {
            if (receiving == null || receiving.isDone()) { receiving = tasks.submit(() -> poll(Stage.TAKEOVER)); }
            if (processing == null || processing.isDone()) { processing = tasks.submit(() -> poll(Stage.HIGHLIGHT)); }
            if (workers.hasRegisteredWorkers() && !tasks.isShutdown()) { queue.heartbeat(); }
        } catch (RuntimeException error) {
            log.warn("Highlight scheduling failed, errorType: {}", error.getClass().getName());
        }
    }

    /** 两个执行槽各自轮询同一批待办，耗时精剪不阻塞新任务接管。 */
    private void poll(Stage stage) {
        try {
            for (Map.Entry<StreamMessageId, Map<String, String>> entry : queue.pending().entrySet()) {
                run(stage, entry);
                if (Thread.currentThread().isInterrupted()) { return; }
            }
            if (stage == Stage.HIGHLIGHT) { localFiles.cleanup(queue.activeJobIds()); }
        } catch (IOException | RuntimeException error) {
            log.error("Highlight polling failed, type: {}", stage, error);
        }
    }

    /** 接管成功只确认落盘，只有终态回执才移除待办。单批异常不影响其他批次。 */
    private void run(Stage stage, Map.Entry<StreamMessageId, Map<String, String>> entry) {
        String jobId = entry.getValue().get("jobId");
        long started = System.nanoTime();
        try {
            boolean accepted = entry.getValue().containsKey("accepted");
            if (accepted != (stage == Stage.HIGHLIGHT)) { return; }
            String payload = entry.getValue().get(accepted ? "accepted" : "job");
            HighlightJob job = JSON.parseObject(payload, HighlightJob.class);
            if (!job.getJobId().equals(jobId)) { throw new IllegalArgumentException("Highlight job ID mismatch"); }
            HighlightReceipt receipt = accepted ? handler.handle(job) : handler.prepare(job);
            if (receipt != null) { queue.complete(entry.getKey(), receipt); }
            log.info("Compute task succeeded, type: {}, taskId: {}, executionMillis: {}, outcome: {}", stage, jobId,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), receipt == null ? "ACCEPTED" : receipt.getOutcome());
        } catch (Exception error) {
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            log.error("Compute task failed, type: {}, taskId: {}, executionMillis: {}", stage, jobId,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error);
        }
    }

    /** 中断沿原媒体命令传播，消息保持 pending，恢复仍读同一输入和产物。 */
    @PreDestroy
    public void close() {
        if (ticker != null) { ticker.cancel(true); }
        if (receiving != null) { receiving.cancel(true); }
        if (processing != null) { processing.cancel(true); }
        tasks.shutdownNow();
        try { queue.unavailable(); }
        catch (RuntimeException error) { log.warn("Cannot remove readiness, TTL will expire, errorType: {}", error.getClass().getName()); }
    }
}
