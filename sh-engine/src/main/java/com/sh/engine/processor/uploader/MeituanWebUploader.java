package com.sh.engine.processor.uploader;

import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.model.video.RemoteSeverVideo;
import com.sh.engine.processor.uploader.meituan.MeituanWebUploadClient;
import com.sh.engine.processor.uploader.meta.MeituanWorkMetaData;
import com.sh.message.service.MsgSendService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;

/** Uploads highlight.mp4 to Meituan Creator using Java HTTP and saved web login state. */
@Slf4j
@Component
public class MeituanWebUploader extends Uploader {
    @Resource
    private MsgSendService msgSendService;

    @Override
    public String getType() {
        return UploadPlatformEnum.MEI_TUAN_VIDEO.getType();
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
        MeituanWorkMetaData metadata = (MeituanWorkMetaData) request.getMetadata();
        File coverFile = extractFirstFrameCover(recordPath, videoFile);

        log.info("begin meituan Java HTTP upload, video: {}, cover: {}",
                videoFile.getAbsolutePath(), coverFile.getAbsolutePath());
        try (MeituanWebUploadClient client = new MeituanWebUploadClient(
                getAccoutFile(), msgSendService)) {
            MeituanWebUploadClient.UploadResult result = client.upload(videoFile, coverFile,
                    metadata);
            saveUploadedVideo(recordPath, new RemoteSeverVideo(result.getContentId(),
                    videoFile.getAbsolutePath()));
            log.info("meituan Java HTTP upload success, video: {}, contentId: {}, videoKey: {}",
                    videoFile.getAbsolutePath(), result.getContentId(), result.getVideoKey());
        }
        return true;
    }
}
