package com.sh.engine.task.highlight;

import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.task.HttpInputs;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.io.IOException;
import java.nio.file.*;

/** 候选文件只在摘要校验通过后原子提交。 */
@Component
public class CandidateDownloader {
    @Resource
    private HttpInputs http;

    /** 有效本地文件优先；过期或明确不存在返回 false，网络/权限故障抛出以保留重试。 */
    public boolean download(HighlightJob.Asset asset, Path target) throws IOException {
        if (valid(asset, target)) { return true; }
        if (asset.getDownloadExpiresAt() <= System.currentTimeMillis()) { return false; }
        Files.createDirectories(target.getParent());
        Path pending = target.resolveSibling(target.getFileName() + ".part");
        if (!http.download(asset.getDownloadUrl(), pending, asset.getBytes())) { return false; }
        if (!valid(asset, pending)) { throw new IOException("Candidate checksum mismatch: " + asset.getFilename()); }
        Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        FileStoreUtil.forceDirectory(target.getParent());
        return true;
    }

    /** 文件存在不足以证明接管成功；每次恢复仍核对不可变长度和摘要。 */
    public static boolean valid(HighlightJob.Asset asset, Path target) throws IOException {
        return Files.isRegularFile(target) && Files.size(target) == asset.getBytes()
                && asset.getSha256().equals(FileStoreUtil.sha256(target.toFile()));
    }
}
