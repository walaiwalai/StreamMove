package com.sh.engine.processor.uploader;

import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.utils.VideoFileUtil;
import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.model.video.RemoteSeverVideo;
import com.sh.engine.service.NetDiskCopyService;
import com.sh.message.service.MsgSendService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import javax.annotation.Resource;
import java.io.File;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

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
        for (File targetFile : files) {
            RemoteSeverVideo remoteSeverVideo = getUploadedVideo(recordPath, targetFile);
            if (remoteSeverVideo != null) {
                log.info("video has been uploaded to {}, file: {}", getType(), targetFile.getAbsolutePath());
                continue;
            }
            remoteSeverVideo = uploadFile(targetFile, request);
            saveUploadedVideo(recordPath, remoteSeverVideo);
        }


        return true;
    }

    private RemoteSeverVideo uploadFile(File targetFile, UploadRequest request) {
        String renameSuffix = request.getRenameSuffix();
        UploadPlatformEnum platform = UploadPlatformEnum.of(getType());
        netDiskCopyService.copyFileToNetDisk(platform, targetFile, request.getStreamerName());

        // 部分主播会被网盘判定为违规，按配置对上传后的文件后缀进行重命名（默认不重命名）
        if (StringUtils.isNotBlank(renameSuffix)) {
            try {
                netDiskCopyService.renameFileSuffix(platform, targetFile, request.getStreamerName(), renameSuffix);
            } catch (Exception e) {
                log.error("rename file suffix failed, file: {}, suffix: {}", targetFile.getAbsolutePath(), renameSuffix, e);
            }
        }
        return new RemoteSeverVideo(targetFile.getName(), targetFile.getAbsolutePath());
    }

    /**
     * 最大并行上传数量
     */
    @Override
    public int getMaxUploadParallel() {
        return 1;
    }
}
