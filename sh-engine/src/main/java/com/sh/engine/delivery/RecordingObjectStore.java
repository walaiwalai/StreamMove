package com.sh.engine.delivery;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.utils.FileStoreUtil;
import com.sh.common.constant.UploadPlatform;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.uploader.UploadedVideo;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.repo.StreamerRepoService;
import com.sh.engine.processor.uploader.BiliWebUploader;
import com.sh.engine.model.bili.BiliWebVideoUploadCommand;
import com.sh.common.service.OssUploadService;
import com.sh.common.delivery.RecordingJob.Asset;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** 整场视频上传到 B 站，弹幕由 OSS 生命周期回收。 */
@Component
public class RecordingObjectStore {
    private static final int WINDOW_MINUTES = 24 * 60;
    @Resource
    private OssUploadService oss;
    @Resource
    private BiliWebUploader biliWebUploader;
    @Resource
    private StreamerRepoService streamerRepoService;

    /** 上传原片时共用 B 站发布许可。已上传的分 P 没有可恢复的授权，重入时跳过交付，不重复传视频。 */
    public List<Asset> uploadVideos(List<File> videos, StreamerConfig config) throws IOException, InterruptedException {
        String cookies = biliWebUploader.resolveBiliCookies(config);
        String uid = BiliWebUploader.uploadUid(cookies);
        if (uid == null) { throw new IOException("Missing Bilibili account identity"); }
        String platform = UploadPlatform.BILI_WEB.getType();
        String path = videos.get(0).getParent();
        RecordingProgress status = RecordingProgress.loadFromFile(path);
        if (status == null || status.isFinishPost(platform) || status.getBiliWebPostedAid() != null
                || status.getUploadInfo().containsKey(platform)) {
            throw new IOException("Recording progress unavailable or already uploaded");
        }
        File exclusive = new File(path, platform);
        Semaphore slots = UploadPlatform.BILI_WEB.getUploadSlots();
        if (!slots.tryAcquire()) { throw new IOException("Bilibili upload busy"); }
        long bytes = 0;
        try {
            List<Asset> assets = new ArrayList<>();
            for (File file : videos) {
                Asset asset = describe(file);
                asset.setDownloadExpiresAt(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(WINDOW_MINUTES));
                BiliWebVideoUploadCommand upload = BiliWebVideoUploadCommand.forDelivery(file, cookies);
                UploadedVideo uploaded = upload.upload();
                if (uploaded == null) { throw new IOException("Recording UPOS upload failed"); }
                bytes += asset.getBytes();
                // 逐 P 先保存投稿文件名。后续分片、弹幕或 Redis 失败不影响已完成的上传。
                if (!new File(exclusive, file.getName()).isFile()) {
                    status.setBiliWebUploadUid(uid);
                    status.finishUpload(platform, file.getName(), uploaded.getServerFileName(), asset.getBytes());
                    status.writeSelfToFile(path);
                }
                asset.setDownloadUrl(upload.uploadUrl());
                asset.setUposAuth(upload.uploadAuthorization());
                asset.validateDownload();
                assets.add(asset);
            }
            return assets;
        } finally {
            slots.release();
            if (bytes > 0) { streamerRepoService.updateTrafficGB(config.getName(), (float) bytes / 1024 / 1024 / 1024); }
        }
    }

    /** 弹幕复用普通 OSS 上传和临时下载地址。 */
    public Asset uploadDanmaku(String jobId, File directory) throws IOException {
        File file = new File(directory, RecordingJob.DANMAKU_FILE);
        if (!file.isFile() || file.length() == 0) { return null; }
        Asset asset = describe(file);
        asset.setDownloadExpiresAt(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(WINDOW_MINUTES));
        asset.setDownloadUrl(oss.uploadAndGetUrl(file, "recordings/" + jobId + "/" + file.getName(), WINDOW_MINUTES));
        return asset;
    }

    /** 消费端按文件名、长度和摘要校验下载内容。 */
    private Asset describe(File file) throws IOException {
        Asset asset = new Asset();
        asset.setFilename(file.getName());
        asset.setBytes(file.length());
        asset.setSha256(FileStoreUtil.sha256(file));
        return asset;
    }
}
