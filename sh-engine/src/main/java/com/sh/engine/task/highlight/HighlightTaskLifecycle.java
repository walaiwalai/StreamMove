package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sh.config.utils.ExecutorPoolUtil;
import com.sh.engine.task.ComputeTaskWorkers;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FilenameUtils;
import org.redisson.api.RMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.util.*;
import java.util.concurrent.*;

/** 接管只消费跨机交付，精剪只消费已落盘任务，两个执行槽互不等待。 */
@Component
@ConditionalOnProperty(name = "streammove.mode", havingValue = "task")
@Slf4j
public class HighlightTaskLifecycle {
    private static final int WORKER_COUNT = 2;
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
            if (receiving == null || receiving.isDone()) { receiving = tasks.submit(this::receive); }
            if (processing == null || processing.isDone()) { processing = tasks.submit(() -> process(false)); }
            if (workers.hasRegisteredWorkers() && !tasks.isShutdown()) { queue.heartbeat(); }
        } catch (RuntimeException error) {
            log.warn("Highlight scheduling failed, errorType: {}", error.getClass().getName());
        }
    }

    /** 交接成功且本地任务可恢复后再移除请求，单批失败保留原请求。 */
    private void receive() {
        process(true);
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
        String id = entry.getKey();
        try {
            HighlightJob job = JSON.parseObject(entry.getValue(), HighlightJob.class);
            if (!id.equals(job.getJobId()) || !id.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Highlight job ID mismatch");
            }
            if (!localFiles.received(id)) {
                if (queue.refreshPending(job, entry.getValue())) {
                    return;
                }
                localFiles.save(handler.prepare(job));
            }
            requests.remove(id, entry.getValue());
            log.info("Compute task succeeded, type: TAKEOVER, taskId: {}, executionMillis: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (JSONException error) {
            // 解析错误可能回显带临时授权的待办原文。
            log.error("Compute task failed, type: TAKEOVER, taskId: {}, executionMillis: {}, errorType: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error.getClass().getName());
        } catch (Exception error) {
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            log.error("Compute task failed, type: TAKEOVER, taskId: {}, executionMillis: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error);
        }
    }

    /** 接收线程只回传终态，精剪线程只处理本地未完成任务。 */
    private void process(boolean report) {
        try {
            for (Path file : localFiles.pending()) {
                if (Thread.currentThread().isInterrupted()) { return; }
                processOne(file, report);
            }
        } catch (IOException | RuntimeException error) {
            log.error("Local highlight polling failed", error);
        }
    }

    /** 先可靠保存最终结果，回传失败和重启都只补发回执。 */
    private void processOne(Path file, boolean report) {
        String id = FilenameUtils.getBaseName(file.getFileName().toString());
        long started = System.nanoTime();
        try {
            byte[] bytes;
            try { bytes = Files.readAllBytes(file); }
            catch (NoSuchFileException sent) { return; }
            HighlightReceipt receipt = JSON.parseObject(bytes, HighlightReceipt.class);
            receipt.validate(id);
            if (report) {
                if (receipt.getOutcome() != null) {
                    queue.complete(receipt);
                    localFiles.sent(id);
                }
                return;
            }
            if (receipt.getOutcome() != null) { return; }
            receipt = handler.handle(receipt);
            localFiles.save(receipt);
            log.info("Compute task succeeded, type: HIGHLIGHT, taskId: {}, executionMillis: {}, outcome: {}", id,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), receipt.getOutcome());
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
