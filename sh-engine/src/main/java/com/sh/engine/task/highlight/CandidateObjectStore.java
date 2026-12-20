package com.sh.engine.task.highlight;

import com.sh.config.utils.FileStoreUtil;
import com.sh.config.configuration.DriverMode;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.model.config.CommonParamKey;
import com.sh.engine.model.bili.BiliWebVideoUploadCommand;
import com.sh.engine.service.OssUploadService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import com.sh.engine.task.highlight.HighlightJob.Asset;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.Date;
import java.util.Set;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** driver 仅将候选 MP4 临时交给 UPOS。弹幕、旧批次和失败回退继续使用原 OSS。 */
@Slf4j
@Component
@DriverMode
public class CandidateObjectStore {
    @Resource
    private OssUploadService oss;
    @Resource private CommonParamCache commonParamCache;
    @Value("${sh.video-save.path}/.highlight-outbox") private Path outbox;
    // 这是本地接管预算，不假设平台承诺的凭证有效期或保留期。
    private static final long INTAKE_MILLIS = TimeUnit.DAYS.toMillis(1);

    /** 重试使用同一对象名，只有远端内容与本地一致才生成任务引用。 */
    public Asset upload(String jobId, File file) throws IOException, InterruptedException {
        Asset asset = new Asset();
        asset.setKey("candidates/" + jobId + "/" + file.getName());
        asset.setFilename(file.getName());
        asset.setBytes(file.length());
        asset.setSha256(FileStoreUtil.sha256(file));
        asset.validate(jobId);
        if (file.getName().endsWith(".mp4") && uploadVideo(jobId, file, asset)) { return asset; }
        asset.setVersionId(oss.putImmutable(file, asset.getKey(), asset.getSha256()));
        return asset;
    }

    /** 复用分片和合片命令，不调用投稿、合集或发布状态入口。登录信息不进入素材。 */
    private boolean uploadVideo(String jobId, File file, Asset asset) throws InterruptedException {
        try {
            String cookies = commonParamCache.get(CommonParamKey.BILI_COOKIES);
            if (cookies == null || cookies.trim().isEmpty()) {
                log.warn("Candidate UPOS credentials missing, falling back to OSS, jobId: {}", jobId);
                return false;
            }
            long started = System.currentTimeMillis();
            BiliWebVideoUploadCommand upload = BiliWebVideoUploadCommand.forCandidate(file, cookies);
            if (upload.upload() != null) {
                asset.setKey("upos/" + jobId + "/" + asset.getFilename());
                asset.setDownloadUrl(upload.uploadUrl());
                asset.setUposAuth(upload.uploadAuthorization());
                asset.setDownloadExpiresAt(started + INTAKE_MILLIS);
                asset.validateDownload();
                return true;
            }
        } catch (RuntimeException error) {
            // 上游异常可能包含凭据，只记录类型。中断不能继续产生上传副作用。
            if (Thread.currentThread().isInterrupted()) { throw error; }
            log.warn("Candidate UPOS failed, falling back to OSS, jobId: {}, filename: {}, errorType: {}",
                    jobId, file.getName(), error.getClass().getName());
            asset.setKey("candidates/" + jobId + "/" + asset.getFilename());
            asset.clearDownloadAuthorization();
            return false;
        }
        log.warn("Falling back to OSS for candidate, jobId: {}, filename: {}", jobId, file.getName());
        return false;
    }

    /** 录播目录可先清理，接管前用同盘硬链接保留回退输入，不复制整份视频。 */
    public void retain(HighlightJob job, Path work) throws IOException {
        job.validate();
        for (Asset asset : job.assets()) {
            if (!asset.viaUpos()) { continue; }
            Path source = work.resolve(asset.getFilename());
            try {
                Path link = retained(asset);
                Files.createDirectories(outbox);
                if (Files.isSymbolicLink(source) || Files.isSymbolicLink(outbox)) {
                    throw new IOException("Unexpected candidate link");
                }
                if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) { Files.createLink(link, source); }
                if (Files.isSymbolicLink(link) || !Files.isSameFile(source, link)) {
                    throw new IOException("Candidate link conflict");
                }
                // 硬链接继承源文件的旧时间；从交付时起给未入队链接完整的清理宽限期。
                Files.setLastModifiedTime(link, FileTime.fromMillis(System.currentTimeMillis()));
                FileStoreUtil.forceDirectory(outbox);
            } catch (IOException | UnsupportedOperationException error) {
                log.warn("Cannot retain candidate, falling back to OSS, jobId: {}, filename: {}",
                        job.getJobId(), asset.getFilename(), error);
                moveToOss(job.getJobId(), asset, source);
            }
        }
    }

    /** 仅允许从已校验的原候选生成 OSS 版本，不重新剪辑，不更改输入摘要。 */
    private void moveToOss(String jobId, Asset asset, Path source) throws IOException {
        if (Files.isSymbolicLink(source) || !CandidateDownloader.valid(asset, source)) {
            throw new IOException("Retained candidate missing or changed: " + asset.getFilename());
        }
        String key = "candidates/" + jobId + "/" + asset.getFilename();
        String version = oss.putImmutable(source.toFile(), key, asset.getSha256());
        asset.setKey(key);
        asset.setVersionId(version);
        asset.clearDownloadAuthorization();
    }

    /** 入队前进程退出不会把临时令牌留在磁盘；重试只补传失去授权的候选。 */
    public void recoverVideo(String jobId, Asset asset, Path source) throws IOException {
        asset.validate(jobId);
        if (!asset.viaUpos() || !source.getFileName().toString().equals(asset.getFilename())) {
            throw new IOException("Invalid interrupted candidate upload");
        }
        moveToOss(jobId, asset, source);
    }

    /** 混合批次只补传不可用的视频，OSS 资产则仅重签。 */
    void refresh(String jobId, Asset asset) throws IOException {
        asset.validate(jobId);
        if (asset.viaUpos()) { moveToOss(jobId, asset, retained(asset)); }
        authorize(Collections.singletonList(asset));
    }

    /** 用逻辑批次和已验证的文件名定位，UPOS 回退后仍能找到同一份副本。 */
    private Path retained(Asset asset) throws IOException {
        String[] parts = asset.getKey().split("/");
        if (parts.length != 3 || !parts[1].matches("[a-f0-9]{64}") || Files.isSymbolicLink(outbox)) {
            throw new IOException("Invalid candidate outbox reference");
        }
        asset.validate(parts[1]);
        return outbox.resolve(parts[1] + "-" + asset.getFilename());
    }

    /** 沿用回执轮询，离线跳过或入队前退出遗留的链接仅在无待办且超过接管窗口后回收。 */
    void cleanupOrphans(Set<String> pending) throws IOException {
        if (!Files.isDirectory(outbox, LinkOption.NOFOLLOW_LINKS)) { return; }
        long cutoff = System.currentTimeMillis() - INTAKE_MILLIS;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(outbox, "*.mp4")) {
            for (Path path : files) {
                String name = path.getFileName().toString();
                if (name.matches("[a-f0-9]{64}-[a-zA-Z0-9_.-]+[.]mp4") && !pending.contains(name.substring(0, 64))
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoff) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    /** 同一批临时地址共用一天的接管窗口，续签只更新授权。 */
    public void authorize(List<Asset> assets) {
        Date expiration = new Date(System.currentTimeMillis() + INTAKE_MILLIS);
        for (Asset asset : assets) {
            if (asset.viaUpos()) { asset.validateDownload(); continue; }
            asset.setDownloadUrl(oss.signDownload(asset.getKey(), asset.getVersionId(), expiration));
            asset.setDownloadExpiresAt(expiration.getTime());
            asset.validateDownload();
        }
    }

    /** 只删除接管确认中已校验的对象与版本，任一失败保留整条回执重试。 */
    public void delete(List<Asset> assets) throws IOException {
        for (Asset asset : assets) {
            if (!asset.viaUpos()) { oss.deleteAndVerify(asset.getKey(), asset.getVersionId()); }
            if (asset.getFilename() != null && asset.getFilename().endsWith(".mp4")
                    && Files.isDirectory(outbox, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(retained(asset));
            }
        }
    }
}
