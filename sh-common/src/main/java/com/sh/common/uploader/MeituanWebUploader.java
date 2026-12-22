package com.sh.common.uploader;

import com.sh.common.constant.UploadPlatform;
import com.sh.common.uploader.meituan.MeituanWebUploadClient;
import com.sh.common.service.WeComBotNotifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;

/** Uploads highlight.mp4 to Meituan Creator using Java HTTP and saved web login state. */
@Slf4j
@Component
public class MeituanWebUploader extends Uploader {
    @Resource
    private WeComBotNotifier weComBotNotifier;

    @Override
    public String getType() {
        return UploadPlatform.MEI_TUAN_VIDEO.getType();
    }

    @Override
    public void initUploader() {
        File accountFile = getAccountFile();
        File accountDir = accountFile.getAbsoluteFile().getParentFile();
        if (accountDir == null || (!accountDir.isDirectory() && !accountDir.mkdirs())) {
            throw new IllegalStateException("无法创建美团账号目录: "
                    + (accountDir == null ? "null" : accountDir.getAbsolutePath()));
        }
    }

    @Override
    public boolean upload(UploadRequest request) throws Exception {
        String recordPath = request.getRecordPath();
        File videoFile = request.singleVideo();
        if (getUploadedVideo(recordPath, videoFile) != null) {
            log.info("highlight video has already been uploaded to meituan, skip: {}",
                    videoFile.getAbsolutePath());
            return true;
        }

        initUploader();
        PublicationMetadata metadata = request.getMetadata();
        File coverFile = extractFirstFrameCover(recordPath, videoFile);

        log.info("begin meituan Java HTTP upload, video: {}, cover: {}",
                videoFile.getAbsolutePath(), coverFile.getAbsolutePath());
        try (MeituanWebUploadClient client = new MeituanWebUploadClient(
                getAccountFile(), weComBotNotifier)) {
            MeituanWebUploadClient.UploadResult result = client.upload(videoFile, coverFile,
                    metadata);
            saveUploadedVideo(recordPath, new UploadedVideo(result.getContentId(),
                    videoFile.getAbsolutePath()));
            log.info("meituan Java HTTP upload success, video: {}, contentId: {}, videoKey: {}",
                    videoFile.getAbsolutePath(), result.getContentId(), result.getVideoKey());
        }
        return true;
    }
}
