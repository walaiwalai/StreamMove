package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.sh.config.configuration.DriverMode;
import com.sh.config.utils.ExecutorPoolUtil;
import com.sh.message.service.MsgSendService;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** driver 独立消费接管与结果回执，不依赖录播状态机或 task 精剪进度。 */
@Component
@DriverMode
@Slf4j
public class DriverHighlightReceipts {
    @Resource private HighlightTaskQueue queue;
    @Resource private CandidateObjectStore store;
    @Resource private MsgSendService messages;
    @Value("${system.env.flag}") private String producerId;
    private ScheduledFuture<?> work;

    /** 沿用原回执轮询周期和调度池，不再新增 Quartz/cron 调度体系。 */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        work = ExecutorPoolUtil.getFlushPool().scheduleWithFixedDelay(this::poll, 0, 10, TimeUnit.SECONDS);
    }

    /** 两条通道各自处理失败，精剪通知故障不能阻塞接管清理。 */
    private void poll() {
        transfers();
        receipts();
        try {
            store.cleanupOrphans(queue.requests().readAllKeySet());
        } catch (IOException | RuntimeException error) {
            log.warn("Candidate outbox cleanup deferred, producer: {}, errorType: {}", producerId, error.getClass().getName());
        }
    }

    /** 独立处理有界控制消息；接管清理与地址重签均不依赖精剪完成。 */
    private void transfers() {
        try {
            RMap<String, String> transfers = queue.transfers(producerId);
            for (Map.Entry<String, String> entry : transfers.readAllMap().entrySet()) {
                processTransfer(transfers, entry);
            }
        } catch (RuntimeException error) {
            log.error("Candidate transfer polling failed, producer: {}", producerId, error);
        }
    }

    /** 接管只删除明确版本，重签只更新访问凭证；单批失败保留消息继续重试。 */
    private void processTransfer(RMap<String, String> transfers, Map.Entry<String, String> entry) {
        long started = System.nanoTime();
        String jobId = "unknown";
        try {
            HighlightTransfer takeover = JSON.parseObject(entry.getValue(), HighlightTransfer.class);
            takeover.validate();
            jobId = takeover.getJobId();
            if (!producerId.equals(takeover.getProducerId()) || !entry.getKey().equals(takeover.getKind() + ":" + jobId)) {
                throw new IllegalArgumentException("Takeover identity mismatch");
            }
            if (takeover.getKind() == HighlightTransfer.Kind.REFRESH_ASSET) {
                refreshAsset(takeover);
            } else if (takeover.getKind() == HighlightTransfer.Kind.RENEW_DOWNLOADS) {
                store.authorize(takeover.getAssets());
                queue.downloadsReady(takeover);
            } else {
                store.delete(takeover.getAssets());
            }
            transfers.remove(entry.getKey(), entry.getValue());
            log.info("Candidate transfer succeeded, taskId: {}, executionMillis: {}", jobId,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (JSONException error) {
            // 刷新请求会读取带授权的原待办，解析异常不得回显消息正文。
            log.error("Candidate transfer failed, taskId: {}, executionMillis: {}, errorType: {}", jobId,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error.getClass().getName());
        } catch (Exception error) {
            log.error("Candidate transfer failed, taskId: {}, executionMillis: {}", jobId,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error);
        }
    }

    /** 只替换仍在等待、身份一致的素材。重复请求不复活已接管任务。 */
    private void refreshAsset(HighlightTransfer transfer) throws IOException {
        if (transfer.getAssets().size() != 1) { throw new IOException("Expected one candidate reference"); }
        String id = transfer.getJobId();
        RMap<String, String> requests = queue.requests();
        String original = requests.get(id);
        if (original == null) { return; }
        HighlightJob job = JSON.parseObject(original, HighlightJob.class);
        job.validate();
        if (!producerId.equals(job.getProducerId()) || !id.equals(job.getJobId())) {
            throw new IOException("Candidate refresh identity mismatch");
        }
        for (HighlightJob.Asset asset : job.assets()) {
            if (!asset.equals(transfer.getAssets().get(0))) { continue; }
            store.refresh(id, asset);
            requests.replace(id, original, JSON.toJSONString(job));
            return;
        }
    }

    /** 结果通知只反映精剪/发布结果，不触发 OSS 或云端原片清理。 */
    private void receipts() {
        try {
            RMap<String, String> results = queue.results(producerId);
            for (Map.Entry<String, String> entry : results.readAllMap().entrySet()) {
                processReceipt(results, entry);
            }
        } catch (RuntimeException error) {
            log.warn("Highlight receipt polling failed, producer: {}, errorType: {}", producerId, error.getClass().getName());
        }
    }

    /** 单条通知异常仅保留自己的消息。 */
    private void processReceipt(RMap<String, String> results, Map.Entry<String, String> entry) {
        try {
            HighlightReceipt receipt = JSON.parseObject(entry.getValue(), HighlightReceipt.class);
            if (!producerId.equals(receipt.getProducerId()) || !entry.getKey().equals(receipt.getJobId())
                    || receipt.getOutcome() == null) {
                throw new IllegalArgumentException("Invalid highlight receipt");
            }
            messages.sendText("精彩任务 " + receipt.getJobId() + ": " + receipt.getOutcome());
            results.remove(entry.getKey(), entry.getValue());
            log.info("Highlight receipt received, jobId: {}, outcome: {}", receipt.getJobId(), receipt.getOutcome());
        } catch (RuntimeException error) {
            log.error("Highlight receipt failed, messageId: {}", entry.getKey(), error);
        }
    }

    @PreDestroy
    public void close() {
        if (work != null) { work.cancel(true); }
    }
}
