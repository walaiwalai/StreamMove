package com.sh.engine.processor.uploader;

import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.model.video.RemoteSeverVideo;
import com.sh.engine.processor.uploader.douyin.DouyinWebUploadClient;
import com.sh.engine.processor.uploader.meta.DouyinWorkMetaData;
import com.sh.message.service.MsgSendService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;

/** Uploads highlight.mp4 with Java HTTP media transfer and the Creator page security context. */
@Slf4j
@Component
public class DouyinWebUploader extends Uploader {
    @Resource
    private MsgSendService msgSendService;

    @Override
    public String getType() {
        return UploadPlatformEnum.DOU_YIN_WEB.getType();
    }

    @Override
    public int getMaxUploadParallel() {
        return 1;
    }

    @Override
    public void initUploader() {
        File accountFile = getAccoutFile();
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

        RemoteSeverVideo uploaded = getUploadedVideo(recordPath, videoFile);
        if (uploaded != null) {
            log.info("highlight video has already been uploaded to douyin, skip: {}",
                    videoFile.getAbsolutePath());
            return true;
        }

        initUploader();
        DouyinWorkMetaData metadata = (DouyinWorkMetaData) request.getMetadata();
        File coverFile = extractFirstFrameCover(recordPath, videoFile);

        log.info("begin douyin web HTTP upload, video: {}, cover: {}",
                videoFile.getAbsolutePath(), coverFile.getAbsolutePath());
        try (DouyinWebUploadClient client = new DouyinWebUploadClient(
                getAccoutFile(), msgSendService)) {
            DouyinWebUploadClient.UploadResult result = client.upload(videoFile, coverFile, metadata);
            saveUploadedVideo(recordPath, new RemoteSeverVideo(result.getItemId(),
                    videoFile.getAbsolutePath()));
            log.info("douyin web HTTP upload success, video: {}, itemId: {}, videoId: {}",
                    videoFile.getAbsolutePath(), result.getItemId(), result.getVideoId());
        }
        return true;
    }
}
