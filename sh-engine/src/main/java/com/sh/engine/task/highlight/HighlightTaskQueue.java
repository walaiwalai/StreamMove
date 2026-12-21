package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.*;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import javax.annotation.*;
import java.time.Duration;
import java.util.*;

/** Redis 只保留 task 心跳和待下载的整场录像。 */
@Component
@Slf4j
public class HighlightTaskQueue {
    private static final String PREFIX = "sm:highlights:delivery:";
    private static final int CAPACITY = 8;
    private static final int READY_SECONDS = 30;
    // 按消息身份直接去重，容量与在线检查必须和写入原子执行。
    private static final String ENQUEUE =
            "if redis.call('HEXISTS',KEYS[1],ARGV[1])==1 then return 1 end "
            + "if redis.call('EXISTS',KEYS[2])==0 then return -1 end "
            + "if redis.call('HLEN',KEYS[1])>=tonumber(ARGV[3]) then return 0 end "
            + "return redis.call('HSET',KEYS[1],ARGV[1],ARGV[2])";
    @Resource private RedissonClient highlightRedisClient;
    private RMap<String, String> requests;
    private RBucket<String> readiness;

    @PostConstruct
    void init() {
        readiness = highlightRedisClient.getBucket(PREFIX + "ready", StringCodec.INSTANCE);
        requests = highlightRedisClient.getMap(PREFIX + "requests", StringCodec.INSTANCE);
    }

    /** Mac 离线与 Redis 读取失败严格区分；异常必须传播。 */
    public boolean isReady() {
        return readiness.isExists();
    }

    /** 整场接收和本地处理调度启动后刷新短 TTL。 */
    public void heartbeat() {
        readiness.set("ready", Duration.ofSeconds(READY_SECONDS));
    }

    /** 显式退出时去掉就绪，崩溃由 TTL 失效。 */
    public void unavailable() {
        readiness.delete();
    }

    /** 上传前跳过满队列，入队时再由 Redis 原子限制容量。 */
    public boolean full() {
        return requests.size() >= CAPACITY;
    }

    /** 离线或容量不足时放弃本批，不让 driver 重新上传。 */
    public boolean submit(HighlightJob job) {
        job.validate();
        for (HighlightJob.Asset asset : job.assets()) { asset.validateDownload(); }
        Long result = highlightRedisClient.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE,
                ENQUEUE, RScript.ReturnType.LONG, Arrays.asList(requests.getName(), readiness.getName()),
                job.getJobId(), JSON.toJSONString(job), CAPACITY);
        if (result <= 0) {
            log.info("Skipping highlight submission, jobId: {}, reason: {}", job.getJobId(), result == 0 ? "full" : "offline");
        }
        return result > 0;
    }

    /** task 保存本地任务后移除对应请求。 */
    RMap<String, String> requests() {
        return requests;
    }

    /** 已入队的批次沿用原授权，不重复上传。 */
    public boolean pending(String jobId) {
        return requests.containsKey(jobId);
    }
}
