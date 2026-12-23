package com.sh.common.delivery;

import com.alibaba.fastjson.JSON;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Driver 按场次投递，单台 Task 保存本地索引后移除待办。 */
@Component
public class RecordingJobQueue {
    private static final String READY = "sm:highlights:delivery:ready";
    private static final String REQUESTS = "sm:highlights:delivery:requests";
    private static final int BACKLOG_LIMIT = 8;

    @Resource
    private StringRedisTemplate redis;

    /** 接收和本地处理调度启动后刷新短期心跳。 */
    public void heartbeat() {
        redis.opsForValue().set(READY, "ready", 30, TimeUnit.SECONDS);
    }

    /** 正常退出立即下线，进程异常退出时由心跳过期。 */
    public void unavailable() {
        redis.delete(READY);
    }

    /** 上传前和入队前都检查。多个 Driver 同时交付时允许短暂超过阈值。 */
    public boolean accepting() {
        return redis.hasKey(READY) && redis.opsForHash().size(REQUESTS) < BACKLOG_LIMIT;
    }

    /** 已入队的场次无需重复上传。 */
    public boolean pending(String jobId) {
        return redis.opsForHash().hasKey(REQUESTS, jobId);
    }

    /** HSETNX 保留最先交付的素材和授权。重复交付视为成功。 */
    public boolean submit(RecordingJob job) {
        job.validate();
        for (RecordingJob.Asset asset : job.assets()) { asset.validateDownload(); }
        if (!accepting()) { return pending(job.getJobId()); }
        redis.opsForHash().putIfAbsent(REQUESTS, job.getJobId(), JSON.toJSONString(job));
        return true;
    }

    /** 读取本轮待办，下载失败的记录保留到下一轮。 */
    public Map<String, String> requests() {
        return redis.<String, String>opsForHash().entries(REQUESTS);
    }

    /** 仅由 Task 移除已接收或格式非法的记录。 */
    public void remove(String jobId) {
        redis.opsForHash().delete(REQUESTS, jobId);
    }
}
