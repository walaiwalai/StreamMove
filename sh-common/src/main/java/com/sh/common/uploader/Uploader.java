package com.sh.common.uploader;

import com.microsoft.playwright.Page;
import com.sh.common.constant.UploadPlatform;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.media.VideoCoverCmd;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import cn.hutool.core.io.FileUtil;

/**
 * @Author caiwen
 * @Date 2024 09 28 22 26
 **/
public abstract class Uploader {
    @Value("${sh.account-save.path}")
    private String accountSavePath;

    public abstract String getType();


    /**
     * 初始化上传器
     * 如：用户cookies获取
     */
    public abstract void initUploader();

    public void preProcess(String recordPath) {
    }

    /**
     * 上传
     *
     * @return
     */
    public abstract boolean upload(UploadRequest request) throws Exception;

    /** 单视频平台从交付文件提取封面，各平台保留独立目录以免并发覆盖。 */
    protected File extractFirstFrameCover(String recordPath, File video) throws IOException, InterruptedException {
        File directory = new File(recordPath, getType() + "-cover");
        Files.createDirectories(directory.toPath());
        File cover = new File(directory, FileUtil.getPrefix(video) + "#1.jpg");
        VideoCoverCmd.extract(video, cover);
        return cover;
    }

    protected UploadedVideo getUploadedVideo(String recordPath, File videoFile) {
        RecordingProgress recordingProgress = RecordingProgress.loadFromFile(recordPath);
        String remoteFileName = recordingProgress.fetchRemoteVideoName(getType(), videoFile.getName());
        return StringUtils.isNotBlank(remoteFileName) ? new UploadedVideo(remoteFileName, videoFile.getAbsolutePath()) : null;
    }

    protected void saveUploadedVideo(String recordPath, UploadedVideo uploadedVideo) {
        RecordingProgress recordingProgress = RecordingProgress.loadFromFile(recordPath);
        File media = new File(uploadedVideo.getLocalFilePath());
        recordingProgress.finishUpload(getType(), media.getName(), uploadedVideo.getServerFileName(), media.length());
        recordingProgress.writeSelfToFile(recordPath);
    }

    /**
     * 获取账号保存文件
     *
     * @return 账号文件
     */
    protected File getAccountFile() {
        return new File(accountSavePath, UploadPlatform.of(getType()).getAccountFileName());
    }

    protected void snapshot(Page page) {
        File snapshotFile = new File(accountSavePath, getType() + "-" + System.currentTimeMillis() + ".png");
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get(snapshotFile.getAbsolutePath())).setFullPage(true));
    }
}
