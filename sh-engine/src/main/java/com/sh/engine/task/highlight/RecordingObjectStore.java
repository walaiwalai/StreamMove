package com.sh.engine.task.highlight;

import com.sh.config.utils.FileStoreUtil;
import com.sh.config.configuration.DriverMode;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.model.config.CommonParamKey;
import com.sh.engine.model.bili.BiliWebVideoUploadCommand;
import com.sh.engine.service.OssUploadService;
import com.sh.engine.task.highlight.HighlightJob.Asset;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.util.*;
import org.apache.commons.lang3.StringUtils;
import java.util.concurrent.TimeUnit;

/** 整场视频上传到 B 站，弹幕由 OSS 生命周期回收。 */
@Component
@DriverMode
public class RecordingObjectStore {
    private static final int WINDOW_MINUTES = 24 * 60;
    @Resource private OssUploadService oss;
    @Resource private CommonParamCache commonParamCache;

    /** 整场固定使用同一份素材登录，正式通用和主播专属账号均不能用于中转。 */
    public List<Asset> uploadVideos(List<File> videos, String streamerCookies) throws IOException, InterruptedException {
        String cookies = commonParamCache.get(CommonParamKey.BILI_MATERIAL_COOKIES);
        String uid = uid(cookies);
        String common = commonParamCache.get(CommonParamKey.BILI_COOKIES);
        if ((StringUtils.isNotBlank(common) && uid.equals(uid(common)))
                || (StringUtils.isNotBlank(streamerCookies) && uid.equals(uid(streamerCookies)))) {
            throw new IOException("Material and publication accounts must differ");
        }
        List<Asset> assets = new ArrayList<>();
        for (File video : videos) { assets.add(uploadVideo(video, cookies)); }
        return assets;
    }

    /** 无法确定身份时停止临时交付，避免把不同会话误判为不同账号。 */
    private String uid(String cookies) throws IOException {
        String uid = null;
        for (String field : StringUtils.defaultString(cookies).split(";")) {
            String value = field.trim();
            if (!value.startsWith("DedeUserID=")) { continue; }
            if (uid != null) { throw new IOException("Ambiguous Bilibili account"); }
            uid = StringUtils.substringAfter(value, "=");
        }
        if (uid == null || !uid.matches("[1-9][0-9]*")) { throw new IOException("Missing Bilibili account identity"); }
        return uid;
    }

    /** 上传后只传递下载所需的临时授权，不调用投稿接口。 */
    private Asset uploadVideo(File file, String cookies) throws IOException, InterruptedException {
        Asset asset = describe(file);
        asset.setDownloadExpiresAt(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(WINDOW_MINUTES));
        BiliWebVideoUploadCommand upload = BiliWebVideoUploadCommand.forMaterial(file, cookies);
        if (upload.upload() == null) { throw new IOException("Recording UPOS upload failed"); }
        asset.setDownloadUrl(upload.uploadUrl());
        asset.setUposAuth(upload.uploadAuthorization());
        asset.validateDownload();
        return asset;
    }

    /** 弹幕复用普通 OSS 上传和临时下载地址。 */
    public Asset uploadDanmaku(String jobId, File directory) throws IOException {
        File file = new File(directory, HighlightJob.DANMAKU_FILE);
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
