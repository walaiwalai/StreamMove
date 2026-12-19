package com.sh.engine.processor.uploader;

import com.microsoft.playwright.Page;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.model.video.RemoteSeverVideo;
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
    private static final String COVER_SCALE = "scale=trunc(iw/2)*2:trunc(ih/2)*2";

    @Value("${sh.account-save.path}")
    private String accountSavePath;

    public abstract String getType();


    /**
     * 最大并行处理量
     */
    public abstract int getMaxUploadParallel();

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
        Files.deleteIfExists(cover.toPath());
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", video.getAbsolutePath(),
                "-vf", COVER_SCALE + ",format=yuv420p", "-frames:v", "1", "-q:v", "5",
                "-update", "1", cover.getAbsolutePath());
        if (!cover.isFile() || cover.length() == 0) {
            throw new IOException("Cannot extract publication cover, video: " + video);
        }
        return cover;
    }

    protected RemoteSeverVideo getUploadedVideo(String recordPath, File videoFile) {
        FileStatusModel fileStatusModel = FileStatusModel.loadFromFile(recordPath);
        String remoteFileName = fileStatusModel.fetchRemoteVideoName(getType(), videoFile.getName());
        return StringUtils.isNotBlank(remoteFileName) ? new RemoteSeverVideo(remoteFileName, videoFile.getAbsolutePath()) : null;
    }

    protected void saveUploadedVideo(String recordPath, RemoteSeverVideo remoteSeverVideo) {
        FileStatusModel fileStatusModel = FileStatusModel.loadFromFile(recordPath);
        File media = new File(remoteSeverVideo.getLocalFilePath());
        fileStatusModel.finishUpload(getType(), media.getName(), remoteSeverVideo.getServerFileName(), media.length());
        fileStatusModel.writeSelfToFile(recordPath);
    }

    /**
     * 获取账号保存文件
     *
     * @return 账号文件
     */
    protected File getAccoutFile() {
        return new File(accountSavePath, UploaderFactory.getAccountFileName(getType()));
    }

    protected void snapshot(Page page) {
        File sapshotFile = new File(accountSavePath, getType() + "-" + System.currentTimeMillis() + ".png");
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get(sapshotFile.getAbsolutePath())).setFullPage(true));
    }
}
