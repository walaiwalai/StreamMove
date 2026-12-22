package com.sh.engine.processor;

import cn.hutool.core.io.FileUtil;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.StatusManager;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.constant.RecordingFiles;
import com.sh.common.constant.UploadPlatform;
import com.sh.engine.constant.RecordStageEnum;
import com.sh.engine.constant.RecordTaskStateEnum;
import com.sh.engine.model.RecordContext;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.engine.processor.uploader.RecordingMetadata;
import com.sh.common.uploader.Uploader;
import com.sh.common.uploader.UploadRequest;
import com.sh.config.repo.StreamerRepoService;
import java.io.File;
import java.util.*;
import com.sh.common.uploader.PublicationService;
import com.sh.common.uploader.PublicationService.PublicationResult;
import com.sh.common.service.WeComBotNotifier;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.stream.Collectors;

/**
 * @Author caiwen
 * @Date 2023 12 18 23 35
 **/
@Component
@Slf4j
public class WorkUploadStageProcessor extends AbstractStageProcessor {
    @Resource
    private PublicationService publicationService;
    @Resource
    private StatusManager statusManager;
    @Resource
    private WeComBotNotifier weComBotNotifier;
    @Resource
    private StreamerRepoService streamerRepoService;


    @Override
    public void processInternal(RecordContext context) {
        String streamerName = StreamerInfoHolder.getCurStreamerName();
        StreamerConfig config = ConfigFetcher.getStreamerInfoByName(streamerName);
        if (CollectionUtils.isEmpty(config.getUploadPlatforms())) { return; }
        for (Map.Entry<String, List<File>> recording : context.getProcessedRecordFiles().entrySet()) {
            String path = recording.getKey();
            if (!FileUtil.exist(path) || statusManager.isPathOccupied(path, streamerName)) { continue; }
            for (String platform : config.getUploadPlatforms()) {
                uploadRecording(path, platform, recording.getValue(), config);
            }
        }
    }

    /** 上传阶段只消费明确文件及参数，逐平台恢复原发布进度。 */
    private void uploadRecording(String path, String platform, List<File> videos, StreamerConfig config) {
        Uploader uploader = publicationService.getUploader(platform);
        if (uploader == null || !statusManager.lockRecordForSubmission(path, platform)) { return; }
        PublicationResult result;
        try {
            RecordingProgress before = RecordingProgress.loadFromFile(path);
            if (before == null || before.isFinishPost(platform)) { return; }
            if (UploadPlatform.isHighlightOnly(platform)) {
                videos = videos.stream().filter(file -> RecordingFiles.HL_VIDEO.equals(file.getName()))
                        .collect(Collectors.toList());
                if (videos.isEmpty()) {
                    // 沿用旧投稿契约，无成片时该平台无需投稿，绝不改投原片。
                    before.finishPost(platform);
                    before.writeSelfToFile(path);
                    log.info("No highlight delivered, skipping platform: {}, path: {}", platform, path);
                    return;
                }
            }
            try {
                result = publicationService.publish(platform, new UploadRequest(path, videos,
                        RecordingMetadata.forPlatform(platform, config, path), config.getNetDiskFileRenameSuffix(), config.getName()));
            } finally {
                recordUploadedTraffic(path, platform, before, videos);
            }
        } finally {
            statusManager.releaseRecordForSubmission(path);
        }
        if (result == PublicationResult.BUSY) { return; }
        log.info("Recording publication finished, platform: {}, path: {}, result: {}", platform, path, result);
        weComBotNotifier.sendText(path + " 上传" + (result == PublicationResult.SUCCESS ? "成功" : "失败") + ", 类型: " + platform);
    }

    /** driver 按本次新增的逐文件成功记录统计流量，包括部分上传成功的情况。 */
    private void recordUploadedTraffic(String path, String platform, RecordingProgress before, List<File> videos) {
        RecordingProgress after = RecordingProgress.loadFromFile(path);
        if (after == null) {
            return;
        }
        long bytes = 0;
        for (File video : videos) {
            if (!before.isUpload(platform, video.getName()) && after.isUpload(platform, video.getName())) {
                long uploaded = after.uploadedBytes(platform, video.getName());
                bytes += uploaded > 0 ? uploaded : video.length();
            }
        }
        if (bytes > 0) {
            streamerRepoService.updateTrafficGB(StreamerInfoHolder.getCurStreamerName(),
                    (float) bytes / 1024 / 1024 / 1024);
        }
    }

    @Override
    public RecordTaskStateEnum acceptState() {
        return RecordTaskStateEnum.VIDEO_PROCESS_FINISH;
    }


    @Override
    public RecordStageEnum getStage() {
        return RecordStageEnum.VIDEO_UPLOAD;
    }

    @Override
    public RecordTaskStateEnum targetState() {
        return RecordTaskStateEnum.VIDEO_UPLOAD_FINISH;
    }
}
