package com.sh.engine.processor.uploader;

import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.model.video.RemoteSeverVideo;
import com.sh.engine.processor.uploader.meta.WechatVideoMetaData;
import com.sh.engine.processor.uploader.wechat.WechatVideoWebUploadClient;
import com.sh.message.service.MsgSendService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;

/** Uploads highlight.mp4 to WeChat Channels using Java HTTP and the saved web login state. */
@Slf4j
@Component
public class WechatVideoWebUploader extends Uploader {
    @Resource
    private MsgSendService msgSendService;

    @Override
    public String getType() {
        return UploadPlatformEnum.WECHAT_VIDEO_WEB.getType();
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
            throw new IllegalStateException("无法创建微信视频号账号目录: "
                    + (accountDir == null ? "null" : accountDir.getAbsolutePath()));
        }
    }

    @Override
    public boolean upload(UploadRequest request) throws Exception {
        String recordPath = request.getRecordPath();
        File videoFile = request.singleVideo();
        if (getUploadedVideo(recordPath, videoFile) != null) {
            log.info("highlight video has already been uploaded to wechat channels, skip: {}",
                    videoFile.getAbsolutePath());
            return true;
        }

        initUploader();
        WechatVideoMetaData metadata = (WechatVideoMetaData) request.getMetadata();
        File coverFile = extractFirstFrameCover(recordPath, videoFile);

        log.info("begin wechat channels Java HTTP upload, video: {}, cover: {}",
                videoFile.getAbsolutePath(), coverFile.getAbsolutePath());
        try (WechatVideoWebUploadClient client = new WechatVideoWebUploadClient(
                getAccoutFile(), msgSendService)) {
            WechatVideoWebUploadClient.UploadResult result = client.upload(videoFile, coverFile,
                    metadata);
            saveUploadedVideo(recordPath, new RemoteSeverVideo(result.getClientId(),
                    videoFile.getAbsolutePath()));
            log.info("wechat channels upload success, video: {}, clientId: {}, draftId: {}",
                    videoFile.getAbsolutePath(), result.getClientId(), result.getDraftId());
        }
        return true;
    }
}
