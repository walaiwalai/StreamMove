package com.sh.engine.service;

import java.io.File;

/**
 * OSS (Object Storage Service) Upload Service interface.
 * <p>
 * Provides methods to upload files to cloud storage and obtain public URLs.
 * Required for ASR services that need public HTTP URLs for audio files.
 *
 * @Author : caiwen
 * @Date: 2026/2/19
 */
public interface OssUploadService {
    int URL_EXPIRATION_MINUTES = 60;

    /**
     * Upload a file with a specific key/name to OSS.
     *
     * @param file the file to upload
     * @param key  the object key (path in bucket)
     * @return the public HTTP URL of the uploaded file
     */
    default String uploadAndGetUrl(File file, String key) {
        return uploadAndGetUrl(file, key, URL_EXPIRATION_MINUTES);
    }

    /** 上传文件并按交付所需时长签发下载地址。 */
    String uploadAndGetUrl(File file, String key, int minutes);

    /**
     * 读取 OSS 中的图片，并转换为可上传的 data URL。
     *
     * @param key bucket 内的图片对象 key
     * @return 包含图片 MIME 类型和 Base64 内容的 data URL
     */
    String getImageDataUrl(String key);

    /**
     * Delete a file from OSS by its key.
     *
     * @param key the object key to delete
     */
    void delete(String key);
}
