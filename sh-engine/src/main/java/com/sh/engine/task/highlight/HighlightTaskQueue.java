package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.*;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.time.Duration;
import java.util.*;

/** Redis 只传递候选、接管确认、下载授权和最终结果。 */
@Component
@Slf4j
public class HighlightTaskQueue {
    private static final String PREFIX = "sm:highlights:delivery:";
    private static final int CAPACITY = 8;
    private static final int REPLY_CAPACITY = CAPACITY * 4;
    private static final int READY_SECONDS = 30;
    // 按消息身份直接去重，容量与在线检查必须和写入原子执行。
    private static final String ENQUEUE =
            "if redis.call('HEXISTS',KEYS[1],ARGV[1])==1 then return 1 end "
            + "if KEYS[2] and redis.call('EXISTS',KEYS[2])==0 then return -1 end "
            + "if redis.call('HLEN',KEYS[1])>=tonumber(ARGV[3]) then return 0 end "
            + "return redis.call('HSET',KEYS[1],ARGV[1],ARGV[2])";
    @Resource private RedissonClient computeRedissonClient;
    private RMap<String, String> requests;
    private RBucket<String> readiness;

    @PostConstruct
    void init() {
        readiness = computeRedissonClient.getBucket(PREFIX + "ready", StringCodec.INSTANCE);
        requests = computeRedissonClient.getMap(PREFIX + "requests", StringCodec.INSTANCE);
    }

    /** Mac 离线与 Redis 读取失败严格区分；异常必须传播。 */
    public boolean isReady() {
        return readiness.isExists();
    }

    /** 仅在计算 worker 和长任务消费入口就绪时刷新短 TTL。 */
    public void heartbeat() {
        readiness.set("ready", Duration.ofSeconds(READY_SECONDS));
    }

    /** 显式退出时去掉就绪，崩溃由 TTL 失效。 */
    public void unavailable() {
        readiness.delete();
    }

    /** 截图和候选上传之前先检查容量，最终入队仍用原子限制处理多 driver 竞争。 */
    public void requireCapacity() {
        if (requests.size() >= CAPACITY) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                    "Highlight task queue is full");
        }
    }

    /** 已交付或确认离线跳过时返回 true，容量不足返回 false 留待重试。 */
    public boolean submit(HighlightJob job) {
        job.validate();
        for (HighlightJob.Asset asset : job.assets()) { asset.validateDownload(); }
        return enqueue(requests, job.getJobId(), JSON.toJSONString(job));
    }

    /** 只有候选请求需要 Mac 心跳，回执在掉线恢复后仍可发送。 */
    private boolean enqueue(RMap<String, String> channel, String key, String payload) {
        boolean request = channel.getName().equals(requests.getName());
        List<Object> keys = request ? Arrays.asList(channel.getName(), readiness.getName())
                : Collections.singletonList(channel.getName());
        Long result = computeRedissonClient.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE,
                ENQUEUE, RScript.ReturnType.LONG, keys, key, payload, request ? CAPACITY : REPLY_CAPACITY);
        if (result == -1) {
            log.info("Mac disconnected before submission, skipping highlights, job: {}", key);
        }
        return result != 0;
    }

    /** 单台 Mac 只读取尚未交接的候选，落盘并发出接管确认后才移除。 */
    RMap<String, String> requests() {
        return requests;
    }

    /** 已入队的批次沿用原授权，不重复上传。 */
    public boolean pending(String jobId) {
        return requests.containsKey(jobId);
    }

    /** 避免 driver 已经换源后仍用轮询快照里的旧对象确认接管。 */
    boolean refreshPending(HighlightJob job, String snapshot) {
        if (job.assets().stream().noneMatch(HighlightJob.Asset::viaUpos)) { return false; }
        return transfers(job.getProducerId()).containsKey(HighlightTransfer.Kind.REFRESH_ASSET + ":" + job.getJobId())
                || !snapshot.equals(requests.get(job.getJobId()));
    }

    /** 混合批次每次只请求刷新当前不可下载的一项，接管前保留原待办。 */
    void refreshAsset(HighlightJob job, HighlightJob.Asset failed) {
        HighlightTransfer transfer = HighlightTransfer.of(job, HighlightTransfer.Kind.REFRESH_ASSET);
        transfer.setAssets(Collections.singletonList(failed.reference()));
        sendTransfer(transfer);
        throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Candidate asset refresh pending");
    }

    /** 回执通道满时保留本地结果，下次只重发通知。 */
    public void complete(HighlightReceipt receipt) {
        if (receipt.getOutcome() == null) { throw new IllegalArgumentException("Missing highlight outcome"); }
        if (!enqueue(results(receipt.getProducerId()), receipt.getJobId(), JSON.toJSONString(receipt))) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Highlight receipt queue is full");
        }
    }

    /** 先让 driver 可以删除 OSS，下载请求由接收端在本地任务可恢复后移除。 */
    public void confirmTakeover(HighlightJob job) {
        sendTransfer(HighlightTransfer.of(job, HighlightTransfer.Kind.ACCEPTED));
    }

    /** 接管和续签各按批次去重，同一批次的两种消息互不覆盖。 */
    private void sendTransfer(HighlightTransfer transfer) {
        String key = transfer.getKind() + ":" + transfer.getJobId();
        if (!enqueue(transfers(transfer.getProducerId()), key, JSON.toJSONString(transfer))) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Candidate transfer queue is full");
        }
    }

    /** 先尝试读取重签回复，尚无有效回复时保留 pending 并请求 driver；不重传媒体。 */
    public void renewDownloads(HighlightJob job) {
        String saved = computeRedissonClient.<String>getBucket(PREFIX + "downloads:" + job.getJobId(), StringCodec.INSTANCE).get();
        if (saved != null && job.useDownloadAuthorization(JSON.parseArray(saved, HighlightJob.Asset.class))) { return; }
        sendTransfer(HighlightTransfer.of(job, HighlightTransfer.Kind.RENEW_DOWNLOADS));
        throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                "Candidate download authorization is pending");
    }

    /** 回复只缓存短期访问凭证，不存处理状态；重签不会刷新 OSS 对象年龄。 */
    public void downloadsReady(HighlightTransfer transfer) {
        transfer.validate();
        computeRedissonClient.getBucket(PREFIX + "downloads:" + transfer.getJobId(), StringCodec.INSTANCE)
                .set(JSON.toJSONString(transfer.getAssets()), Duration.ofDays(1));
    }

    /** driver 自己的回执通道，不与其他生产者混读。 */
    public RMap<String, String> results(String producerId) {
        return producerChannel(producerId, "results");
    }

    /** 接管确认不与完成通知混排，通知失败不能延迟候选清理。 */
    public RMap<String, String> transfers(String producerId) {
        return producerChannel(producerId, "transfers");
    }

    /** 生产者边界校验同时约束两种回执通道。 */
    private RMap<String, String> producerChannel(String producerId, String channel) {
        if (producerId == null || !producerId.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid receipt producer");
        }
        return computeRedissonClient.getMap(PREFIX + channel + ":" + producerId, StringCodec.INSTANCE);
    }
}
