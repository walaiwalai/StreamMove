package com.sh.engine.service.impl.oss;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.model.GeneratePresignedUrlRequest;
import com.aliyun.oss.model.GenericRequest;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.oss.model.OSSObject;
import com.sh.config.exception.StreamerRecordException;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.util.Collections;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.Assert.assertTrue;

public class AliyunOssUploadServiceImplTest {
    private final AliyunOssUploadServiceImpl service = new AliyunOssUploadServiceImpl();
    private final OSS ossClient = mock(OSS.class);

    @Before
    public void setUp() throws Exception {
        Field clientField = service.getClass().getDeclaredField("ossClient");
        clientField.setAccessible(true);
        clientField.set(service, ossClient);
        Field bucketField = service.getClass().getDeclaredField("bucketName");
        bucketField.setAccessible(true);
        bucketField.set(service, "bucket");
    }

    @Test
    public void ordinaryUploadRetainsOneHourSigningWithoutVersion() throws Exception {
        String key = "danmaku/sample.txt";
        File file = new File("sample.txt");
        when(ossClient.generatePresignedUrl(any(GeneratePresignedUrlRequest.class)))
                .thenReturn(new URL("https://bucket.example.test/danmaku/sample.txt"));
        long before = System.currentTimeMillis();
        service.uploadAndGetUrl(file, key);
        verify(ossClient).putObject(eq("bucket"), eq(key), eq(file), any(ObjectMetadata.class));
        ArgumentCaptor<GeneratePresignedUrlRequest> request = ArgumentCaptor.forClass(GeneratePresignedUrlRequest.class);
        verify(ossClient).generatePresignedUrl(request.capture());
        assertEquals("bucket", request.getValue().getBucketName());
        assertEquals(key, request.getValue().getKey());
        assertTrue(request.getValue().getQueryParameter().isEmpty());
        long expiration = request.getValue().getExpiration().getTime();
        assertTrue(expiration >= before + 3600000L && expiration <= System.currentTimeMillis() + 3600000L);
    }

    @Test
    public void immutableUploadKeepsExistingVersionAndRejectsChangedContents() throws Exception {
        String key = "candidates/test/c001.mp4";
        File file = mock(File.class);
        when(file.length()).thenReturn(12L);
        ObjectMetadata metadata = mock(ObjectMetadata.class);
        when(metadata.getContentLength()).thenReturn(12L);
        when(metadata.getVersionId()).thenReturn("v1");
        when(metadata.getUserMetadata()).thenReturn(Collections.singletonMap("sha256", "same"));
        when(ossClient.doesObjectExist("bucket", key)).thenReturn(true);
        when(ossClient.getObjectMetadata("bucket", key)).thenReturn(metadata);
        assertEquals("v1", service.putImmutable(file, key, "same"));
        try { service.putImmutable(file, key, "different"); Assert.fail("mismatch accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("mismatch")); }
        verify(ossClient, never()).putObject(anyString(), anyString(), any(File.class), any(ObjectMetadata.class));
    }

    @Test
    public void unversionedDeletionVerifiesAbsenceAndPropagatesPermissionErrors() throws Exception {
        String key = "candidates/test/manifest.json";
        OSSException missing = mock(OSSException.class);
        when(missing.getErrorCode()).thenReturn("NoSuchKey");
        OSSException denied = mock(OSSException.class);
        when(denied.getErrorCode()).thenReturn("AccessDenied");
        when(ossClient.getObjectMetadata(any(GenericRequest.class))).thenThrow(missing).thenThrow(denied);
        service.deleteAndVerify(key, null);
        verify(ossClient).deleteObject("bucket", key);
        try { service.deleteAndVerify(key, null); Assert.fail("permission error ignored"); }
        catch (OSSException expected) { assertEquals("AccessDenied", expected.getErrorCode()); }
    }

    @Test
    public void readsOssImageByObjectKey() {
        OSSObject image = mock(OSSObject.class);
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType("application/octet-stream");
        when(image.getObjectMetadata()).thenReturn(metadata);
        when(image.getObjectContent()).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));
        when(ossClient.getObject("bucket", "covers/season.png")).thenReturn(image);

        assertEquals("data:image/png;base64,AQID", service.getImageDataUrl("covers/season.png"));
    }

    @Test(expected = StreamerRecordException.class)
    public void rejectsNonImageObject() {
        OSSObject object = mock(OSSObject.class);
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType("text/plain");
        when(object.getObjectMetadata()).thenReturn(metadata);
        when(ossClient.getObject("bucket", "covers/season.txt")).thenReturn(object);

        service.getImageDataUrl("covers/season.txt");
    }
}
