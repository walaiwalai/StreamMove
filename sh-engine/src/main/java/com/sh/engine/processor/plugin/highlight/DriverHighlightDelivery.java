package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import com.alibaba.fastjson.JSON;
import com.sh.config.configuration.DriverMode;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.task.highlight.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.apache.commons.codec.digest.DigestUtils;
import java.util.*;

/** driver 插件的交付用例：只粗剪与入队，不生成或发布精彩成片。 */
@Component
@DriverMode
@Slf4j
public class DriverHighlightDelivery {
    @Resource private CommonParamCache commonParamCache;
    @Resource private CandidateRecallPlanner planner;
    @Resource private SeiMediaClock clock;
    @Resource private CandidateMediaCutter cutter;
    @Resource private CandidateObjectStore store;
    @Resource private HighlightTaskQueue queue;
    @Value("${system.env.flag}") private String environment;

    /** 首次识别前检查就绪和容量，已准备的批次直接恢复上传，入队后整场即可继续。 */
    public boolean deliver(HighlightProcessContext context, HighlightGame game, HighlightTimelineProvider timeline)
            throws IOException, InterruptedException {
        StreamerConfig config = ConfigFetcher.getStreamerInfoByName(StreamerInfoHolder.getCurStreamerName());
        if (config.getHighlightUploadPlatforms() == null || config.getHighlightUploadPlatforms().isEmpty()) { return true; }
        if (!queue.isReady()) {
            log.info("Mac unavailable, recording highlights skipped, path: {}", context.getRecordPath());
            return true;
        }
        File saved = new File(context.getWorkDirectory(), "job.json");
        HighlightJob job;
        if (saved.isFile()) {
            job = JSON.parseObject(new String(Files.readAllBytes(saved.toPath()), StandardCharsets.UTF_8), HighlightJob.class);
            if (!identity(context, config, game).getJobId().equals(job.getJobId())) {
                throw new IOException("Prepared candidate identity no longer matches the recording");
            }
        } else {
            PublicationPlan publication = publication(config);
            publication.validate();
            queue.requireCapacity();
            List<HighlightEvidence.Frame> frames;
            try {
                frames = timeline.scan(context, game);
            } catch (IOException | RuntimeException error) {
                if (Thread.currentThread().isInterrupted() || queue.isReady()) { throw error; }
                log.info("Mac disconnected during scan, skipping highlights: {}", context.getRecordPath());
                return true;
            }
            List<SeiMediaClock.Source> sources = clock.read(context.getSourceVideos());
            List<CandidateRecallPlanner.Window> windows = planner.recall(context, sources, frames,
                    RemoteHighlightRules.forGame(game, config.getHighlightGamePlayerName()));
            if (windows.isEmpty()) { return true; }
            job = identity(context, config, game);
            job.setPublication(publication);
            job.setCandidates(cutter.cut(context.getWorkDirectory().toPath(), sources, windows));
            FileStoreUtil.saveAtomically(saved, job);
            if (!queue.isReady()) {
                log.info("Mac disconnected during cutting, skipping highlights: {}", context.getRecordPath());
                return true;
            }
        }
        if (queue.pending(job.getJobId())) { return true; }
        uploadPrepared(context, job, saved);
        store.retain(job, context.getWorkDirectory().toPath());
        store.authorize(job.assets());
        return queue.submit(job);
    }

    /** 每个 OSS 版本立即落盘；临时 UPOS 授权只在内存和 Redis 待办中出现。 */
    private void uploadPrepared(HighlightProcessContext context, HighlightJob job, File saved)
            throws IOException, InterruptedException {
        File chat = new File(context.getWorkDirectory(), "candidate-danmaku.json");
        if (job.getDanmaku() == null && chat.isFile() && chat.length() > 0) {
            job.setDanmaku(store.upload(job.getJobId(), chat));
            FileStoreUtil.saveAtomically(saved, job);
        }
        Map<String, HighlightJob.Asset> temporary = new HashMap<>();
        for (HighlightJob.Candidate candidate : job.getCandidates()) {
            File video = new File(context.getWorkDirectory(), candidate.getCandidateId() + ".mp4");
            HighlightJob.Asset asset = candidate.getVideo();
            if (asset == null) {
                asset = store.upload(job.getJobId(), video);
                candidate.setVideo(asset.reference());
                if (asset.viaUpos()) { temporary.put(candidate.getCandidateId(), asset); }
            } else if (asset.viaUpos()) {
                store.recoverVideo(job.getJobId(), asset, video.toPath());
            } else {
                continue;
            }
            FileStoreUtil.saveAtomically(saved, job);
        }
        for (HighlightJob.Candidate candidate : job.getCandidates()) {
            HighlightJob.Asset asset = temporary.get(candidate.getCandidateId());
            if (asset != null) { candidate.setVideo(asset); }
        }
    }

    /** 从本场配置生成固定发布快照，不把数据库配置对象传给 Mac。 */
    private PublicationPlan publication(StreamerConfig config) {
        PublicationPlan plan = new PublicationPlan();
        plan.setPlatforms(new ArrayList<>(config.getHighlightUploadPlatforms()));
        plan.setFailedUploadHours(commonParamCache.failedUploadHours());
        plan.setDescription(config.getDesc());
        plan.setTags(config.getTags() == null ? Collections.emptyList() : new ArrayList<>(config.getTags()));
        plan.setLocation(config.getLocation());
        plan.setRenameSuffix(config.getNetDiskFileRenameSuffix());
        return plan;
    }

    /** 同一录像与生产者重试身份稳定；不使用随机批次 ID 延长 OSS 生命周期。 */
    private HighlightJob identity(HighlightProcessContext context, StreamerConfig config,
                                  HighlightGame game) {
        // 保持原批次摘要的 producerId/env 两段格式，避免升级后重传已准备的对象。
        StringBuilder identity = new StringBuilder(environment).append('/').append(environment).append('/')
                .append(config.getName()).append('/').append(new File(context.getRecordPath()).getName()).append('/').append(game);
        for (File file : context.getSourceVideos()) {
            identity.append('/').append(file.getName()).append(':').append(file.length()).append(':').append(file.lastModified());
        }
        HighlightJob job = new HighlightJob();
        job.setJobId(DigestUtils.sha256Hex(identity.toString()));
        job.setProducerId(environment);
        job.setStreamerName(config.getName());
        job.setCreatorName(config.getHighlightCreatorName());
        job.setGamePlayerName(config.getHighlightGamePlayerName());
        job.setRecordedAt(new File(context.getRecordPath()).getName());
        job.setGame(game);
        job.setReviewPolicy(HighlightReviewPolicy.forGame(game));
        return job;
    }
}
