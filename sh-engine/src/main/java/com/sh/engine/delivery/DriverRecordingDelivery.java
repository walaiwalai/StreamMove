package com.sh.engine.delivery;

import com.sh.common.delivery.HighlightGame;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.RecordingJobQueue;
import com.sh.common.delivery.PublicationPlan;
import com.sh.common.utils.VideoFileUtil;
import com.sh.engine.util.RecordingDirectory;
import java.util.stream.Collectors;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.model.storage.RecordingProgress;
import org.apache.commons.collections4.CollectionUtils;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.common.delivery.HighlightReviewPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.io.*;
import org.apache.commons.codec.digest.DigestUtils;
import java.util.*;

/** Driver 只上传完整分 P 和原始弹幕，不等待 Task 加工。 */
@Component
@Slf4j
public class DriverRecordingDelivery {
    @Resource private CommonParamCache commonParamCache;
    @Resource private RecordingObjectStore store;
    @Resource private RecordingJobQueue queue;
    @Value("${system.env.flag}") private String environment;

    /** 可选交付失败直接跳过本场，原片沿用普通上传流程。 */
    public boolean deliver(String path, HighlightGame game) {
        try {
            StreamerConfig config = ConfigFetcher.getStreamerInfoByName(StreamerInfoHolder.getCurStreamerName());
            boolean merge = CollectionUtils.emptyIfNull(config.getVideoPlugins()).contains(ProcessPluginEnum.DAMAKU_MERGE.getType())
                    && new File(path, RecordingJob.DANMAKU_FILE).length() > 0;
            if (CollectionUtils.isEmpty(config.getHighlightUploadPlatforms())) { game = null; }
            if (game == null && !merge) { return true; }
            if (!queue.accepting()) {
                log.info("Skipping recording delivery, task offline or queue full, path: {}", path);
                return true;
            }
            List<File> videos = RecordingDirectory.listRecordedFiles(path).stream()
                    .filter(file -> file.getName().matches("P[0-9]{1,9}\\.mp4"))
                    .sorted(Comparator.comparingInt(VideoFileUtil::getVideoIndex)).collect(Collectors.toList());
            if (videos.isEmpty() || videos.stream().anyMatch(file -> file.length() == 0)) { return true; }
            RecordingJob job = identity(videos, config, game);
            if (queue.pending(job.getJobId())) { return true; }
            if (merge) {
                RecordingProgress status = RecordingProgress.loadFromFile(path);
                for (File file : videos) {
                    job.getDanmakuTracks().put(file.getName(), status.getMetaMap().get(file.getName()));
                }
            }
            job.setPublication(game == null ? new PublicationPlan() : publication(config));
            job.getPublication().validate();
            job.setVideos(store.uploadVideos(videos, config.getCertainBiliCookies()));
            job.setDanmaku(store.uploadDanmaku(job.getJobId(), new File(path)));
            if (!queue.submit(job)) {
                log.info("Skipping recording submission, task offline or queue full, jobId: {}", job.getJobId());
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException error) {
            if (Thread.currentThread().isInterrupted()) { return false; }
            log.warn("Skipping recording delivery, path: {}, errorType: {}", path, error.getClass().getName());
        }
        return true;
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

    /** Driver 按游戏确定本场预算，Task 直接消费交付时的快照。 */
    private HighlightReviewPolicy reviewPolicy(HighlightGame game) {
        HighlightReviewPolicy policy = new HighlightReviewPolicy();
        policy.setMaxClips(game == HighlightGame.LOL ? 8 : 6);
        policy.setMaxTotalSeconds(game == HighlightGame.LOL ? 600 : 360);
        policy.setMinClipSeconds(1);
        policy.setMaxClipSeconds(game == HighlightGame.LOL ? 120 : 90);
        policy.setMinScore(7);
        return policy;
    }

    /** 按环境和录像生成稳定的任务标识。 */
    private RecordingJob identity(List<File> videos, StreamerConfig config,
                                  HighlightGame game) {
        StringBuilder identity = new StringBuilder(environment).append('/')
                .append(config.getName()).append('/').append(videos.get(0).getParentFile().getName()).append('/').append(game);
        for (File file : videos) {
            identity.append('/').append(file.getName()).append(':').append(file.length()).append(':').append(file.lastModified());
        }
        RecordingJob job = new RecordingJob();
        job.setJobId(DigestUtils.sha256Hex(identity.toString()));
        job.setStreamerName(config.getName());
        job.setCreatorName(config.getHighlightCreatorName());
        job.setGamePlayerName(config.getHighlightGamePlayerName());
        job.setRecordedAt(videos.get(0).getParentFile().getName());
        job.setGame(game);
        if (game != null) { job.setReviewPolicy(reviewPolicy(game)); }
        return job;
    }
}
