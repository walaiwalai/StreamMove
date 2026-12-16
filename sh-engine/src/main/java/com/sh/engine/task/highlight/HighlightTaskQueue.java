package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import org.redisson.api.*;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.time.Duration;
import java.util.*;

/** 候选长任务只有 Stream 的交付语义；处理与投稿进度留在本地 FileStatus。 */
@Component
public class HighlightTaskQueue {
    private static final String PREFIX = "sm:highlights:";
    private static final int CAPACITY = 8;
    private static final int REPLY_CAPACITY = CAPACITY * 4;
    private static final int READY_SECONDS = 30;
    // 交接与入队使用同一条 Stream。已接管消息只保留本地描述，不占用待下载名额。
    private static final String FIND = "local function find(key,id) local count=0 "
            + "for _,entry in ipairs(redis.call('XRANGE',key,'-','+')) do local kind,job "
            + "for i=1,#entry[2],2 do if entry[2][i]=='jobId' then job=entry[2][i+1] else kind=entry[2][i] end end "
            + "if job==id then return entry[1],kind end "
            + "if kind~='accepted' then count=count+1 end end return nil,count end ";
    private static final String ENQUEUE = FIND
            + "local id,count=find(KEYS[1],ARGV[4]) if id then return id end "
            + "if count>=tonumber(ARGV[1]) then return '' end "
            + "return redis.call('XADD',KEYS[1],'*',ARGV[3],ARGV[2],'jobId',ARGV[4])";
    private static final String ACCEPT = FIND
            + "local id,kind=find(KEYS[1],ARGV[1]) if not id then return 0 end "
            + "if kind=='accepted' then return 1 end "
            + "local sent,count=find(KEYS[2],ARGV[2]) "
            + "if not sent then if count>=tonumber(ARGV[5]) then return 0 end "
            + "redis.call('XADD',KEYS[2],'*','transfer',ARGV[3],'jobId',ARGV[2]) end "
            + "redis.call('XADD',KEYS[1],'*','accepted',ARGV[4],'jobId',ARGV[1]) "
            + "redis.call('XDEL',KEYS[1],id) return 1";
    @Resource private RedissonClient computeRedissonClient;
    private RStream<String, String> requests;
    private RBucket<String> readiness;

    @PostConstruct
    void init() {
        readiness = computeRedissonClient.getBucket(PREFIX + "ready", StringCodec.INSTANCE);
        requests = computeRedissonClient.getStream(PREFIX + "requests", StringCodec.INSTANCE);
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
        if (pending().values().stream().filter(entry -> entry.containsKey("job")).count() >= CAPACITY) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                    "Highlight task queue is full");
        }
    }

    /** 按批次身份原子去重后有界入队；响应丢失重试不受本批已占容量阻塞。 */
    public boolean submit(HighlightJob job) {
        job.validate();
        for (HighlightJob.Asset asset : job.assets()) { asset.validateDownload(); }
        return enqueue(requests, CAPACITY, "job", JSON.toJSONString(job), job.getJobId());
    }

    /** 三类消息共用同一个 Redis 原子去重和容量限制。 */
    private boolean enqueue(RStream<String, String> stream, int limit, String field, String payload, String dedupKey) {
        String id = computeRedissonClient.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE,
                ENQUEUE, RScript.ReturnType.VALUE, Collections.singletonList(stream.getName()), limit, payload, field, dedupKey);
        return id != null && !id.isEmpty();
    }

    /** 单台 Mac 读取未完成待办，按消息类型分派阶段，完成回执写入前一直保留原消息。 */
    public Map<StreamMessageId, Map<String, String>> pending() {
        return requests.range(StreamMessageId.MIN, StreamMessageId.MAX);
    }

    /** 先写回执，再移除请求。重试时按任务 ID 去重，发布进度由本地记录保证。 */
    public void complete(StreamMessageId id, HighlightReceipt receipt) {
        RStream<String, String> results = results(receipt.getProducerId());
        if (!enqueue(results, REPLY_CAPACITY, "receipt", JSON.toJSONString(receipt), receipt.getJobId())) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                    "Highlight receipt queue is full");
        }
        requests.remove(id);
    }

    /** 原子发布接管确认和本地待办，响应丢失时不会回到可下载状态。 */
    public void confirmTakeover(HighlightJob job) {
        HighlightTransfer transfer = HighlightTransfer.of(job, HighlightTransfer.Kind.ACCEPTED);
        job.clearDownloadAuthorization();
        Long accepted = computeRedissonClient.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE,
                ACCEPT, RScript.ReturnType.LONG, Arrays.asList(requests.getName(), transfers(job.getProducerId()).getName()),
                job.getJobId(), transfer.getKind() + ":" + job.getJobId(), JSON.toJSONString(transfer),
                JSON.toJSONString(job), REPLY_CAPACITY);
        if (!Long.valueOf(1).equals(accepted)) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Candidate transfer unavailable");
        }
    }

    /** 先尝试读取重签回复，尚无有效回复时保留 pending 并请求 driver；不重传媒体。 */
    public void renewDownloads(HighlightJob job) {
        String saved = computeRedissonClient.<String>getBucket(PREFIX + "downloads:" + job.getJobId(), StringCodec.INSTANCE).get();
        if (saved != null && job.useDownloadAuthorization(JSON.parseArray(saved, HighlightJob.Asset.class))) { return; }
        HighlightTransfer transfer = HighlightTransfer.of(job, HighlightTransfer.Kind.RENEW_DOWNLOADS);
        if (!enqueue(transfers(job.getProducerId()), REPLY_CAPACITY, "transfer", JSON.toJSONString(transfer),
                transfer.getKind() + ":" + job.getJobId())) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Candidate transfer queue is full");
        }
        throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                "Candidate download authorization is pending");
    }

    /** 回复只缓存短期访问凭证，不存处理状态；重签不会刷新 OSS 对象年龄。 */
    public void downloadsReady(HighlightTransfer transfer) {
        transfer.validate();
        computeRedissonClient.getBucket(PREFIX + "downloads:" + transfer.getJobId(), StringCodec.INSTANCE)
                .set(JSON.toJSONString(transfer.getAssets()), Duration.ofDays(1));
    }

    /** 清理排除仍在队列内的任务。 */
    public Set<String> activeJobIds() {
        Set<String> active = new HashSet<>();
        for (Map<String, String> entry : pending().values()) {
            active.add(entry.get("jobId"));
        }
        return active;
    }

    /** driver 自己的回执通道，不与其他生产者混读。 */
    public RStream<String, String> results(String producerId) {
        return producerStream(producerId, "results");
    }

    /** 接管确认不与完成通知混排，通知失败不能延迟候选清理。 */
    public RStream<String, String> transfers(String producerId) {
        return producerStream(producerId, "transfers");
    }

    /** 生产者边界校验同时约束两种回执通道。 */
    private RStream<String, String> producerStream(String producerId, String channel) {
        if (producerId == null || !producerId.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid receipt producer");
        }
        return computeRedissonClient.getStream(PREFIX + channel + ":" + producerId, StringCodec.INSTANCE);
    }
}
