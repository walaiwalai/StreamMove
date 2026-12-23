package com.sh.task.worker;

import com.sh.task.model.RecordingTaskState;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.RecordingJobQueue;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sh.common.utils.ExecutorPoolUtil;
import com.sh.common.service.WeComBotNotifier;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FilenameUtils;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** 接收只消费跨机交付，本地加工只消费已落盘任务，两个执行槽互不等待。 */
@Component
@Slf4j
public class RecordingTaskScheduler {
    private static final int WORKER_COUNT = 2;
    private static final int POLL_SECONDS = 10;
    @Resource private RecordingJobQueue queue;
    @Resource private RecordingTaskProcessor processor;
    @Resource private RecordingTaskStorage storage;
    @Resource private WeComBotNotifier messages;
    private final ExecutorService tasks = new ThreadPoolExecutor(WORKER_COUNT, WORKER_COUNT, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(WORKER_COUNT), new ThreadFactoryBuilder().setNameFormat("recording-task-%d").build(),
            new ThreadPoolExecutor.AbortPolicy());
    private volatile ScheduledFuture<?> ticker;
    private volatile Future<?> receiving;
    private volatile Future<?> processing;

    /** 定时池只调度和刷新心跳，不执行下载、模型请求或编码。 */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        ticker = ExecutorPoolUtil.getFlushPool().scheduleWithFixedDelay(this::tick, 0, POLL_SECONDS, TimeUnit.SECONDS);
    }

    /** 健康检查以本机整场任务调度为准，不依赖其他节点的心跳。 */
    public boolean isRunning() {
        return ticker != null && !ticker.isDone() && !tasks.isShutdown();
    }

    private void tick() {
        try {
            if (receiving == null || receiving.isDone()) { receiving = tasks.submit(this::receive); }
            if (processing == null || processing.isDone()) { processing = tasks.submit(this::process); }
            if (!tasks.isShutdown()) { queue.heartbeat(); }
        } catch (RuntimeException error) {
            log.warn("Recording scheduling failed, errorType: {}", error.getClass().getName());
        }
    }

    /** 交接成功且本地任务可恢复后再移除请求，单批失败保留原请求。 */
    private void receive() {
        try {
            Map<String, String> pending = queue.requests();
            for (Map.Entry<String, String> entry : pending.entrySet()) {
                if (Thread.currentThread().isInterrupted()) { return; }
                receiveOne(entry);
            }
            storage.cleanup(pending.keySet());
        } catch (IOException | RuntimeException error) {
            log.error("Recording intake failed", error);
        }
    }

    /** 重发请求不能覆盖本地终态或重新下载已删除的输入。 */
    private void receiveOne(Map.Entry<String, String> entry) {
        long started = System.nanoTime();
        String id = entry.getKey().matches("[a-f0-9]{64}") ? entry.getKey() : null;
        try {
            RecordingTaskState task;
            try {
                RecordingJob job = JSON.parseObject(entry.getValue(), RecordingJob.class);
                if (id == null || job == null || !id.equals(job.getJobId())) {
                    throw new IllegalArgumentException("Recording job ID mismatch");
                }
                task = storage.received(id) ? null : processor.prepare(job);
            } catch (JSONException | IllegalArgumentException invalid) {
                queue.remove(entry.getKey());
                throw invalid;
            }
            if (task != null) { storage.save(task); }
            queue.remove(id);
            if (task != null) {
                log.info("Compute task finished, type: RECORDING_DOWNLOAD, taskId: {}, streamer: {}, executionMillis: {}, outcome: {}",
                        id, task.getStreamerName(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), task.getOutcome() == null ? "READY" : task.getOutcome());
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            // 解析与 Redis 命令异常可能回显含授权的待办原文。
            log.error("Compute task failed, type: RECORDING_DOWNLOAD, taskId: {}, executionMillis: {}, errorType: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error.getClass().getName());
        }
    }

    /** 加工线程只处理本地未完成任务。 */
    private void process() {
        try {
            for (Path file : storage.pending()) {
                if (Thread.currentThread().isInterrupted()) { return; }
                processOne(file);
            }
        } catch (IOException | RuntimeException error) {
            log.error("Local recording polling failed", error);
        }
    }

    /** 本地结果落盘后直接通知，通知失败不影响投稿进度。 */
    private void processOne(Path file) {
        String id = FilenameUtils.getBaseName(file.getFileName().toString());
        long started = System.nanoTime();
        try {
            RecordingTaskState task = JSON.parseObject(Files.readAllBytes(file), RecordingTaskState.class);
            task.validate(id);
            task = processor.process(task);
            storage.save(task);
            log.info("Compute task finished, type: RECORDING, taskId: {}, streamer: {}, executionMillis: {}, outcome: {}",
                    id, task.getStreamerName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), task.getOutcome());
            try {
                messages.sendText("整场录像任务 " + id + ": " + task.getOutcome());
            } catch (RuntimeException error) {
                log.warn("Recording notification failed, taskId: {}, errorType: {}", id, error.getClass().getName());
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            log.error("Compute task failed, type: RECORDING, taskId: {}, executionMillis: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error);
        }
    }

    /** 中断沿原媒体命令传播，请求和本地任务均可从上次落盘位置恢复。 */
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
