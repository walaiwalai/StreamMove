package com.sh.common.uploader;

import com.sh.common.constant.UploadPlatform;
import com.sh.common.uploader.douyin.DouyinWebUploadClient;
import com.sh.common.service.WeComBotNotifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;

/** Uploads highlight.mp4 with Java HTTP media transfer and the Creator page security context. */
@Slf4j
@Component
public class DouyinWebUploader extends Uploader {
    @Resource
    private WeComBotNotifier weComBotNotifier;

    @Override
    public String getType() {
        return UploadPlatform.DOU_YIN_WEB.getType();
    }

    @Override
    public void initUploader() {
        File accountFile = getAccountFile();
        File accountDir = accountFile.getAbsoluteFile().getParentFile();
        if (accountDir == null || (!accountDir.isDirectory() && !accountDir.mkdirs())) {
            throw new IllegalStateException("无法创建抖音账号目录: "
                    + (accountDir == null ? "null" : accountDir.getAbsolutePath()));
        }
    }

    @Override
    public boolean upload(UploadRequest request) throws Exception {
        String recordPath = request.getRecordPath();
        File videoFile = request.singleVideo();

        UploadedVideo uploaded = getUploadedVideo(recordPath, videoFile);
        if (uploaded != null) {
            log.info("highlight video has already been uploaded to douyin, skip: {}",
                    videoFile.getAbsolutePath());
            return true;
        }

        initUploader();
        PublicationMetadata metadata = request.getMetadata();
        File coverFile = extractFirstFrameCover(recordPath, videoFile);

        log.info("begin douyin web HTTP upload, video: {}, cover: {}",
                videoFile.getAbsolutePath(), coverFile.getAbsolutePath());
        try (DouyinWebUploadClient client = new DouyinWebUploadClient(
                getAccountFile(), weComBotNotifier)) {
            DouyinWebUploadClient.UploadResult result = client.upload(videoFile, coverFile, metadata);
            saveUploadedVideo(recordPath, new UploadedVideo(result.getItemId(),
                    videoFile.getAbsolutePath()));
            log.info("douyin web HTTP upload success, video: {}, itemId: {}, videoId: {}",
                    videoFile.getAbsolutePath(), result.getItemId(), result.getVideoId());
        }
        return true;
    }
}
