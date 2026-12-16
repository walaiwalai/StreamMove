package com.sh.engine.service.impl.oss;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.ClientException;
import com.aliyun.oss.HttpMethod;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.common.comm.Protocol;
import com.aliyun.oss.model.DeleteVersionRequest;
import com.aliyun.oss.model.GeneratePresignedUrlRequest;
import com.aliyun.oss.model.GenericRequest;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.oss.model.OSSObject;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.engine.service.OssUploadService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.DateUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLConnection;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;

/**
 * Alibaba Cloud OSS implementation of OssUploadService.
 * <p>
 * Configuration properties:
 * <ul>
 *   <li>aliyun.oss.endpoint - OSS endpoint (e.g., oss-cn-hangzhou.aliyuncs.com)</li>
 *   <li>aliyun.oss.bucket - OSS bucket name</li>
 *   <li>aliyun.oss.access-key-id - Access Key ID</li>
 *   <li>aliyun.oss.access-key-secret - Access Key Secret</li>
 * </ul>
 *
 * @Author : caiwen
 * @Date: 2026/2/19
 */
@Service
@ConditionalOnExpression("'${streammove.mode:driver}'.equalsIgnoreCase('driver') or '${asr.provider:aliyun}'.equalsIgnoreCase('aliyun')")
@Slf4j
public class AliyunOssUploadServiceImpl implements OssUploadService {

    @Value("${aliyun.oss.endpoint:}")
    private String endpoint;

    @Value("${aliyun.oss.bucket:}")
    private String bucketName;

    @Value("${aliyun.oss.access-key-id:}")
    private String accessKeyId;

    @Value("${aliyun.oss.access-key-secret:}")
    private String accessKeySecret;

    public static final int URL_EXPIRATION_MINUTES = 60;

    private static final String SHA256_METADATA = "sha256";
    private static final int REQUEST_TIMEOUT_MILLIS = 600_000;
    private OSS ossClient;

    @PostConstruct
    public void init() {
        if (StringUtils.isAnyBlank(endpoint, bucketName, accessKeyId, accessKeySecret)) {
            log.info("Aliyun OSS is not configured");
            return;
        }
        try {
            ClientBuilderConfiguration options = new ClientBuilderConfiguration();
            options.setProtocol(Protocol.HTTPS);
            options.setConnectionTimeout(10_000);
            options.setSocketTimeout(60_000);
            options.setConnectionRequestTimeout(10_000);
            options.setRequestTimeoutEnabled(true);
            options.setRequestTimeout(REQUEST_TIMEOUT_MILLIS);
            options.setMaxErrorRetry(2);
            this.ossClient = new OSSClientBuilder().build(endpoint, accessKeyId, accessKeySecret, options);
            log.info("Aliyun OSS client initialized, endpoint: {}, bucket: {}", endpoint, bucketName);
        } catch (RuntimeException e) {
            log.warn("Aliyun OSS client initialization failed, errorType: {}", e.getClass().getName());
        }
    }

    @PreDestroy
    public void destroy() {
        if (ossClient != null) {
            ossClient.shutdown();
            log.info("Aliyun OSS client shut down");
        }
    }

    @Override
    public void download(String key, OutputStream output) throws IOException {
        if (StringUtils.isBlank(key)) {
            throw new IllegalArgumentException("OSS object key is blank");
        }
        try (OSSObject object = getClient().getObject(bucketName, key)) {
            IOUtils.copy(object.getObjectContent(), output);
        }
    }

    @Override
    public String uploadAndGetUrl(File file, String key) {
        OSS client = getClient();
        // Upload file
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(getContentType(file.getName()));
        client.putObject(bucketName, key, file, metadata);

        // Generate signed URL
        Date expiredDate = DateUtils.addMinutes(new Date(), URL_EXPIRATION_MINUTES);
        return signDownload(key, null, expiredDate);
    }

    @Override
    public String putImmutable(File file, String key, String sha256) throws IOException {
        OSS oss = getClient();
        if (!oss.doesObjectExist(bucketName, key)) {
            ObjectMetadata metadata = new ObjectMetadata();
            metadata.addUserMetadata(SHA256_METADATA, sha256);
            metadata.setHeader("x-oss-forbid-overwrite", "true");
            try {
                log.info("Uploading immutable object, key: {}, bytes: {}", key, file.length());
                oss.putObject(bucketName, key, file, metadata);
                log.info("Immutable object uploaded, key: {}", key);
            } catch (OSSException error) {
                if (!"FileAlreadyExists".equals(error.getErrorCode())) { throw error; }
            }
        }
        ObjectMetadata remote = oss.getObjectMetadata(bucketName, key);
        if (remote.getContentLength() != file.length()
                || !sha256.equals(remote.getUserMetadata().get(SHA256_METADATA))) {
            throw new IOException("Immutable OSS object mismatch: " + key);
        }
        return remote.getVersionId();
    }

    @Override
    public String signDownload(String key, String versionId, Date expiration) {
        GeneratePresignedUrlRequest request = new GeneratePresignedUrlRequest(bucketName, key);
        request.setMethod(HttpMethod.GET);
        request.setExpiration(expiration);
        if (versionId != null) {
            request.setQueryParameter(Collections.singletonMap("versionId", versionId));
        }
        return getClient().generatePresignedUrl(request).toString();
    }

    @Override
    public void deleteAndVerify(String key, String versionId) throws IOException {
        OSS oss = getClient();
        if (versionId != null) {
            oss.deleteVersion(new DeleteVersionRequest(bucketName, key, versionId));
        } else {
            oss.deleteObject(bucketName, key);
        }
        GenericRequest check = new GenericRequest(bucketName, key);
        if (versionId != null) { check.setVersionId(versionId); }
        try {
            oss.getObjectMetadata(check);
            throw new IOException("OSS object still exists: " + key);
        } catch (OSSException error) {
            if (!isMissing(error)) { throw error; }
        }
    }

    /** 只有对象或版本已不存在才算删除成功。 */
    private static boolean isMissing(OSSException error) {
        return "NoSuchKey".equals(error.getErrorCode()) || "NoSuchVersion".equals(error.getErrorCode());
    }

    @Override
    public String getImageDataUrl(String key) {
        if (StringUtils.isBlank(key)) {
            throw new StreamerRecordException(ErrorEnum.INVALID_PARAM, "OSS image object key is blank");
        }
        try (OSSObject image = getClient().getObject(bucketName, key)) {
            ObjectMetadata metadata = image.getObjectMetadata();
            String contentType = metadata == null ? null : metadata.getContentType();
            if (StringUtils.isBlank(contentType) || "application/octet-stream".equals(contentType)) {
                contentType = URLConnection.guessContentTypeFromName(key);
            }
            if (!StringUtils.startsWith(contentType, "image/")) {
                throw new StreamerRecordException(ErrorEnum.INVALID_PARAM,
                        "OSS object is not a supported image, key=" + key);
            }
            byte[] imageBytes = IOUtils.toByteArray(image.getObjectContent());
            return "data:" + contentType + ";base64," + Base64.getEncoder().encodeToString(imageBytes);
        } catch (IOException e) {
            throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR,
                    "Failed to read OSS image, key=" + key, e);
        } catch (OSSException | ClientException e) {
            throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR,
                    "Failed to download OSS image, key=" + key, e);
        }
    }

    @Override
    public void delete(String key) {
        getClient().deleteObject(bucketName, key);
    }

    private OSS getClient() {
        if (ossClient == null) {
            throw new UnsupportedOperationException("OSS is not available: check aliyun.oss configuration");
        }
        return ossClient;
    }

    private String getContentType(String fileName) {
        if (fileName.endsWith(".wav")) {
            return "audio/wav";
        } else if (fileName.endsWith(".mp3")) {
            return "audio/mpeg";
        } else if (fileName.endsWith(".mp4")) {
            return "video/mp4";
        }
        return "application/octet-stream";
    }
}
