package com.sh.engine.service;

import java.io.File;
import java.io.OutputStream;
import java.io.IOException;
import java.util.Date;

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
    /** 下载对象到调用方管理的流；本方法不关闭输出流。 */
    void download(String key, OutputStream output) throws IOException;
    /**
     * Upload a file with a specific key/name to OSS.
     *
     * @param file the file to upload
     * @param key  the object key (path in bucket)
     * @return the public HTTP URL of the uploaded file
     */
    String uploadAndGetUrl(File file, String key);

    /** 禁止覆盖已有对象，校验长度和 SHA-256 后返回版本号，未启用版本控制时可为空。 */
    String putImmutable(File file, String key, String sha256) throws IOException;

    /** 为指定对象及可选版本生成临时 GET 地址。 */
    String signDownload(String key, String versionId, Date expiration);

    /** 按明确版本删除并核验，已不存在视为成功。 */
    void deleteAndVerify(String key, String versionId) throws IOException;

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
