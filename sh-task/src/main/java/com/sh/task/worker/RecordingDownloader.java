package com.sh.task.worker;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.UposUrl;
import com.sh.common.utils.FileStoreUtil;
import com.sh.common.utils.DiskSpaceGuard;
import java.io.FileNotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import okhttp3.HttpUrl;
import okhttp3.Request;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import javax.annotation.Resource;
import java.io.IOException;
import java.nio.file.*;

/** 整场输入只在摘要校验通过后原子提交。 */
@Slf4j
@Component
public class RecordingDownloader {
    private static final int DOWNLOAD_ATTEMPTS = 2;
    @Value("${recording.upos.download-host}")
    private String downloadHost;
    @Resource
    private HttpFileDownloader http;

    /** 本地校验通过即可提交。不可用的素材返回 false，临时故障抛出异常以保留待办和断点。 */
    public boolean download(RecordingJob.Asset asset, Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (valid(asset, target)) { return true; }
            throw new IOException("Existing recording input does not match the delivery");
        }
        Files.createDirectories(target.getParent());
        Path pending = target.resolveSibling(target.getFileName() + ".part");
        if (!valid(asset, pending)) {
            if (asset.getDownloadExpiresAt() <= System.currentTimeMillis()) { return false; }
            Request.Builder request = new Request.Builder().url(asset.getDownloadUrl());
            if (!RecordingJob.DANMAKU_FILE.equals(asset.getFilename())) {
                asset.validateDownload();
                request.header("X-Upos-Auth", asset.getUposAuth());
            }
            if (!fetch(request.build(), pending, asset)) {
                Files.deleteIfExists(pending);
                return false;
            }
        }
        Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        FileStoreUtil.forceDirectory(target.getParent());
        return true;
    }

    /** 只替换视频的主机名，保留原路径和授权。配置错误不能向外域发送授权或丢弃原任务。 */
    private Request preferred(Request original) {
        if (original.header("X-Upos-Auth") == null || downloadHost == null
                || original.url().host().equals(downloadHost)) { return original; }
        try {
            HttpUrl url = original.url().newBuilder().host(downloadHost).build();
            UposUrl.validate(url.toString());
            return original.newBuilder().url(url).build();
        } catch (IllegalArgumentException invalid) {
            log.warn("Invalid UPOS download host, using the original host");
            return original;
        }
    }

    /** 原地址拒绝续传也不能抹掉首选节点的临时故障，下一轮仍可从首选节点恢复。 */
    private boolean fetch(Request original, Path pending, RecordingJob.Asset asset) throws IOException {
        Request first = preferred(original);
        IOException interrupted = null;
        for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
            if (asset.getDownloadExpiresAt() <= System.currentTimeMillis()) { return false; }
            Request request = attempt == 1 ? first : original;
            // 校验失败的完整文件不能作为下一次请求的断点。
            if (Files.exists(pending) && Files.size(pending) >= asset.getBytes()) { Files.delete(pending); }
            boolean complete;
            try {
                complete = http.download(request, pending, asset.getBytes());
            } catch (IOException error) {
                if (Thread.currentThread().isInterrupted() || error instanceof FileSystemException
                        || error instanceof FileNotFoundException) { throw error; }
                DiskSpaceGuard.writing(pending.getParent());
                log.warn("Recording download interrupted, taskId: {}, streamer: {}, file: {}, host: {}, attempt: {}, bytes: {}, errorType: {}",
                        MDC.get(HttpFileDownloader.TASK_ID), MDC.get(HttpFileDownloader.STREAMER),
                        pending.getFileName(), request.url().host(), attempt, Files.exists(pending) ? Files.size(pending) : 0,
                        error.getClass().getName());
                interrupted = error;
                continue;
            }
            if (complete && valid(asset, pending)) { return true; }
            if (complete) {
                log.warn("Recording input verification failed, taskId: {}, streamer: {}, file: {}, host: {}, attempt: {}",
                        MDC.get(HttpFileDownloader.TASK_ID), MDC.get(HttpFileDownloader.STREAMER),
                        asset.getFilename(), request.url().host(), attempt);
            }
            if (first == original || (complete && request == original)) { return false; }
        }
        if (interrupted != null) { throw interrupted; }
        return false;
    }

    /** 恢复时核对文件长度和摘要。 */
    public static boolean valid(RecordingJob.Asset asset, Path target) throws IOException {
        return Files.isRegularFile(target) && Files.size(target) == asset.getBytes()
                && asset.getSha256().equals(FileStoreUtil.sha256(target.toFile()));
    }
}
