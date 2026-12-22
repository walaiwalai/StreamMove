package com.sh.common.uploader;

import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.constant.UploadPlatform;
import com.sh.common.service.NetDiskCopyService;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Resource;
import java.io.File;

/**
 * @Author caiwen
 * @Date 2025 03 16 16 45
 **/
@Slf4j
public abstract class AbstractNetDiskUploader extends Uploader {
    @Resource
    private NetDiskCopyService netDiskCopyService;

    @Override
    public void initUploader() {
        // 检查一下文件
        boolean isExisted = netDiskCopyService.checkBasePathExist(UploadPlatform.of(getType()));
        if (!isExisted) {
            throw new StreamMoveException(ErrorCode.INVALID_PARAM);
        }
        log.info("{} uploader init success", getType());
    }

    @Override
    public boolean upload(UploadRequest request) throws Exception {
        String recordPath = request.getRecordPath();
        UploadPlatform platform = UploadPlatform.of(getType());
        for (File targetFile : request.getVideos()) {
            if (getUploadedVideo(recordPath, targetFile) != null) {
                log.info("video has been uploaded to {}, file: {}", getType(), targetFile.getAbsolutePath());
                continue;
            }
            String remoteName = netDiskCopyService.copyFileToNetDisk(platform, targetFile,
                    request.getStreamerName(), request.getRenameSuffix());
            saveUploadedVideo(recordPath, new UploadedVideo(remoteName, targetFile.getAbsolutePath()));
        }
        return true;
    }

}
