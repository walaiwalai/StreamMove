package com.sh.engine.task.highlight;

import com.sh.config.configuration.TaskMode;
import com.sh.config.utils.FileStoreUtil;
import com.sh.config.utils.DiskSpaceGuard;
import java.io.FileNotFoundException;
import com.sh.engine.task.HttpInputs;
import org.springframework.stereotype.Component;
import okhttp3.Request;
import lombok.extern.slf4j.Slf4j;
import javax.annotation.Resource;
import java.io.IOException;
import java.nio.file.*;

/** 整场输入只在摘要校验通过后原子提交。 */
@Slf4j
@Component
@TaskMode
public class RecordingDownloader {
    private static final int DOWNLOAD_ATTEMPTS = 2;
    @Resource
    private HttpInputs http;

    /** 有效本地文件优先；过期、下载失败或校验不符时跳过本批。 */
    public boolean download(HighlightJob.Asset asset, Path target) throws IOException {
        if (valid(asset, target)) { return true; }
        Files.createDirectories(target.getParent());
        Path pending = target.resolveSibling(target.getFileName() + ".part");
        if (!valid(asset, pending)) {
            if (asset.getDownloadExpiresAt() <= System.currentTimeMillis()) { return false; }
            Request.Builder request = new Request.Builder().url(asset.getDownloadUrl());
            if (!HighlightJob.DANMAKU_FILE.equals(asset.getFilename())) {
                asset.validateDownload();
                request.header("X-Upos-Auth", asset.getUposAuth());
            }
            if (!fetch(request.build(), pending, asset) || !valid(asset, pending)) {
                Files.deleteIfExists(pending);
                return false;
            }
        }
        Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        FileStoreUtil.forceDirectory(target.getParent());
        return true;
    }

    /** 视频和弹幕共用有限的 HTTP 重试，中断或本地文件错误交给原流程。 */
    private boolean fetch(Request request, Path pending, HighlightJob.Asset asset) throws IOException {
        for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
            try {
                if (asset.getDownloadExpiresAt() <= System.currentTimeMillis()) { return false; }
                // 超长响应可能恰好写满声明长度后才报错，不能将它当作有效断点。
                if (Files.exists(pending) && Files.size(pending) >= asset.getBytes()) { Files.delete(pending); }
                return http.downloadRequest(request, pending, asset.getBytes());
            } catch (IOException error) {
                if (Thread.currentThread().isInterrupted() || error instanceof FileSystemException
                        || error instanceof FileNotFoundException) { throw error; }
                DiskSpaceGuard.writing(pending.getParent());
                log.warn("Recording download failed, file: {}, attempt: {}, errorType: {}",
                        pending.getFileName(), attempt, error.getClass().getName());
            }
        }
        return false;
    }

    /** 恢复时核对文件长度和摘要。 */
    public static boolean valid(HighlightJob.Asset asset, Path target) throws IOException {
        return Files.isRegularFile(target) && Files.size(target) == asset.getBytes()
                && asset.getSha256().equals(FileStoreUtil.sha256(target.toFile()));
    }
}
