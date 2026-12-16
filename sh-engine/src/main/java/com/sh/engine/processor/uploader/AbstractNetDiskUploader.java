package com.sh.engine.processor.uploader;

import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.model.video.RemoteSeverVideo;
import com.sh.engine.service.NetDiskCopyService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;

import javax.annotation.Resource;
import java.io.File;
import java.util.List;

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
        boolean isExisted = netDiskCopyService.checkBasePathExist(UploadPlatformEnum.of(getType()));
        if (!isExisted) {
            throw new StreamerRecordException(ErrorEnum.INVALID_PARAM);
        }
        log.info("{} uploader init success", getType());
    }

    @Override
    public boolean upload(UploadRequest request) throws Exception {
        String recordPath = request.getRecordPath();
        List<File> files = request.getVideos();
        if (CollectionUtils.isEmpty(files)) {
            log.warn("No video to upload, platform: {}, path: {}", getType(), recordPath);
            return false;
        }
        UploadPlatformEnum platform = UploadPlatformEnum.of(getType());
        for (File targetFile : files) {
            if (getUploadedVideo(recordPath, targetFile) != null) {
                log.info("video has been uploaded to {}, file: {}", getType(), targetFile.getAbsolutePath());
                continue;
            }
            String remoteName = netDiskCopyService.copyFileToNetDisk(platform, targetFile,
                    request.getStreamerName(), request.getRenameSuffix());
            saveUploadedVideo(recordPath, new RemoteSeverVideo(remoteName, targetFile.getAbsolutePath()));
        }
        return true;
    }

    /**
     * 最大并行上传数量
     */
    @Override
    public int getMaxUploadParallel() {
        return 1;
    }
}
