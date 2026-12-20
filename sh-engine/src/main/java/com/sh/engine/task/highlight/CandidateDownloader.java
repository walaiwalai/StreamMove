package com.sh.engine.task.highlight;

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

/** 候选文件只在摘要校验通过后原子提交。 */
@Slf4j
@Component
public class CandidateDownloader {
    private static final int UPOS_ATTEMPTS = 2;
    @Resource
    private HttpInputs http;

    /** 有效本地文件优先；过期或明确不存在返回 false，网络/权限故障抛出以保留重试。 */
    public boolean download(HighlightJob.Asset asset, Path target) throws IOException {
        if (valid(asset, target)) { return true; }
        if (asset.getDownloadExpiresAt() <= System.currentTimeMillis()) { return false; }
        Files.createDirectories(target.getParent());
        Path pending = target.resolveSibling(target.getFileName() + ".part");
        if (asset.viaUpos()) {
            if (!downloadVideo(asset, pending)) { return false; }
        } else {
            if (!http.download(asset.getDownloadUrl(), pending, asset.getBytes())) { return false; }
            if (!valid(asset, pending)) { throw new IOException("Candidate checksum mismatch: " + asset.getFilename()); }
        }
        Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        FileStoreUtil.forceDirectory(target.getParent());
        return true;
    }

    /** 仅向已校验的 UPOS 地址发送本次上传授权；网络重试耗尽后通知 driver 走 OSS。 */
    private boolean downloadVideo(HighlightJob.Asset asset, Path pending) throws IOException {
        asset.validateDownload();
        Request request = new Request.Builder().url(asset.getDownloadUrl()).header("X-Upos-Auth", asset.getUposAuth()).build();
        for (int attempt = 1; attempt <= UPOS_ATTEMPTS; attempt++) {
            try {
                if (!http.downloadRequest(request, pending, asset.getBytes())) { return false; }
            } catch (IOException error) {
                if (Thread.currentThread().isInterrupted() || error instanceof FileSystemException
                        || error instanceof FileNotFoundException) { throw error; }
                DiskSpaceGuard.writing(pending.getParent());
                log.warn("Candidate UPOS download failed, file: {}, attempt: {}, errorType: {}",
                        asset.getFilename(), attempt, error.getClass().getName());
                continue;
            }
            return valid(asset, pending);
        }
        return false;
    }

    /** 文件存在不足以证明接管成功；每次恢复仍核对不可变长度和摘要。 */
    public static boolean valid(HighlightJob.Asset asset, Path target) throws IOException {
        return Files.isRegularFile(target) && Files.size(target) == asset.getBytes()
                && asset.getSha256().equals(FileStoreUtil.sha256(target.toFile()));
    }
}
