package com.sh.engine.service.impl.oss;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.GeneratePresignedUrlRequest;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.oss.model.OSSObject;
import com.sh.config.exception.StreamerRecordException;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.net.URL;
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
