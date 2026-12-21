package com.sh.engine.task.highlight;

import com.sh.config.configuration.TaskMode;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sh.config.utils.ExecutorPoolUtil;
import com.sh.message.service.MsgSendService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FilenameUtils;
import org.redisson.api.RMap;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** 接收只消费跨机交付，精剪只消费已落盘任务，两个执行槽互不等待。 */
@Component
@TaskMode
@Slf4j
public class HighlightTaskLifecycle {
    private static final int WORKER_COUNT = 2;
    private static final int POLL_SECONDS = 10;
    @Resource private HighlightTaskQueue queue;
    @Resource private HighlightTaskHandler handler;
    @Resource private TaskLocalFiles localFiles;
    @Resource private MsgSendService messages;
    private final ExecutorService tasks = new ThreadPoolExecutor(WORKER_COUNT, WORKER_COUNT, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(WORKER_COUNT), new ThreadFactoryBuilder().setNameFormat("highlight-task-%d").build(),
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
            log.warn("Highlight scheduling failed, errorType: {}", error.getClass().getName());
        }
    }

    /** 交接成功且本地任务可恢复后再移除请求，单批失败保留原请求。 */
    private void receive() {
        try {
            RMap<String, String> requests = queue.requests();
            Map<String, String> pending = requests.readAllMap();
            for (Map.Entry<String, String> entry : pending.entrySet()) {
                if (Thread.currentThread().isInterrupted()) { return; }
                receiveOne(requests, entry);
            }
            localFiles.cleanup(pending.keySet());
        } catch (IOException | RuntimeException error) {
            log.error("Highlight intake failed", error);
        }
    }

    /** 重发请求不能覆盖本地终态或重新下载已删除的输入。 */
    private void receiveOne(RMap<String, String> requests, Map.Entry<String, String> entry) {
        long started = System.nanoTime();
        String id = entry.getKey().matches("[a-f0-9]{64}") ? entry.getKey() : null;
        try {
            LocalHighlightTask task;
            try {
                HighlightJob job = JSON.parseObject(entry.getValue(), HighlightJob.class);
                if (id == null || job == null || !id.equals(job.getJobId())) {
                    throw new IllegalArgumentException("Highlight job ID mismatch");
                }
                task = localFiles.received(id) ? null : handler.prepare(job);
            } catch (JSONException | IllegalArgumentException invalid) {
                requests.remove(entry.getKey(), entry.getValue());
                throw invalid;
            }
            if (task != null) { localFiles.save(task); }
            requests.remove(id, entry.getValue());
            if (task != null) {
                log.info("Compute task finished, type: HIGHLIGHT_DOWNLOAD, taskId: {}, executionMillis: {}, outcome: {}", id,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), task.getOutcome() == null ? "READY" : task.getOutcome());
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            // 解析与 Redis 命令异常可能回显含授权的待办原文。
            log.error("Compute task failed, type: HIGHLIGHT_DOWNLOAD, taskId: {}, executionMillis: {}, errorType: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error.getClass().getName());
        }
    }

    /** 精剪线程只处理本地未完成任务。 */
    private void process() {
        try {
            for (Path file : localFiles.pending()) {
                if (Thread.currentThread().isInterrupted()) { return; }
                processOne(file);
            }
        } catch (IOException | RuntimeException error) {
            log.error("Local highlight polling failed", error);
        }
    }

    /** 本地结果落盘后直接通知，通知失败不影响投稿进度。 */
    private void processOne(Path file) {
        String id = FilenameUtils.getBaseName(file.getFileName().toString());
        long started = System.nanoTime();
        try {
            LocalHighlightTask task = JSON.parseObject(Files.readAllBytes(file), LocalHighlightTask.class);
            task.validate(id);
            task = handler.handle(task);
            localFiles.save(task);
            log.info("Compute task finished, type: HIGHLIGHT, taskId: {}, executionMillis: {}, outcome: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), task.getOutcome());
            try {
                messages.sendText("精彩任务 " + id + ": " + task.getOutcome());
            } catch (RuntimeException error) {
                log.warn("Highlight notification failed, taskId: {}, errorType: {}", id, error.getClass().getName());
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            log.error("Compute task failed, type: HIGHLIGHT, taskId: {}, executionMillis: {}", id,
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
