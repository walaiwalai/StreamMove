package com.sh.engine.task.highlight;

import com.aliyun.oss.*;
import com.sh.config.manager.CommonParamCache;
import com.aliyun.oss.model.*;
import com.sh.engine.service.impl.oss.AliyunOssUploadServiceImpl;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.lang.reflect.Field;
import java.net.URL;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class CandidateObjectStoreTest {
    @Test public void candidateSigningUsesTheDriverDeploymentBucketAndOrdinaryEndpoint() throws Exception {
        assertSignedHost("stream-download", "oss-cn-hangzhou.aliyuncs.com");
        assertSignedHost("stream-hl-cut", "oss-ap-southeast-1.aliyuncs.com");
    }

    private void assertSignedHost(String bucket, String endpoint) throws Exception {
        Map<String, Object> config = new HashMap<>();
        config.put("aliyun.oss.access-key-id", "test-id");
        config.put("aliyun.oss.access-key-secret", "test-secret");
        config.put("aliyun.oss.endpoint", endpoint);
        config.put("aliyun.oss.bucket", bucket);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture", config));
            context.getBeanFactory().registerSingleton("commonParamCache", mock(CommonParamCache.class));
            context.register(AliyunOssUploadServiceImpl.class, CandidateObjectStore.class);
            context.refresh();
            HighlightJob.Asset asset = new HighlightJob.Asset();
            asset.setKey("candidates/test/c001.mp4");
            context.getBean(CandidateObjectStore.class).authorize(Collections.singletonList(asset));
            URL url = new URL(asset.getDownloadUrl());
            assertEquals("https", url.getProtocol());
            assertEquals(bucket + "." + endpoint, url.getHost());
        }
    }

    @Test public void authorizesOnlyGetForTheExactVersionWithoutChangingImmutableIdentity() throws Exception {
        OSS sdk = mock(OSS.class);
        CandidateObjectStore store = store(sdk);
        HighlightJob.Asset asset = new HighlightJob.Asset(); asset.setKey("candidates/test/c001.mp4");
        asset.setVersionId("actual-version"); asset.setSha256("stable-hash");
        HighlightJob.Candidate candidate = new HighlightJob.Candidate(); candidate.setVideo(asset);
        HighlightJob job = new HighlightJob(); job.setCandidates(Collections.singletonList(candidate));
        when(sdk.generatePresignedUrl(any(GeneratePresignedUrlRequest.class)))
                .thenReturn(new URL("https://bucket.example.test/object?signature=private"));
        long before = System.currentTimeMillis();
        store.authorize(job.assets());
        ArgumentCaptor<GeneratePresignedUrlRequest> signed = ArgumentCaptor.forClass(GeneratePresignedUrlRequest.class);
        verify(sdk).generatePresignedUrl(signed.capture());
        assertEquals(HttpMethod.GET, signed.getValue().getMethod());
        assertEquals("actual-version", signed.getValue().getQueryParameter().get("versionId"));
        assertTrue(asset.getDownloadExpiresAt() >= before + 86400000);
        assertEquals("stable-hash", asset.getSha256());
        assertNull(asset.reference().getDownloadUrl());
        assertFalse(asset.toString().contains("signature=private"));
    }

    @Test public void permanentlyDeletesTheDeclaredVersionAndChecksThatVersion() throws Exception {
        OSS sdk = mock(OSS.class);
        CandidateObjectStore store = store(sdk);
        HighlightJob.Asset asset = new HighlightJob.Asset(); asset.setKey("candidates/test/c001.mp4");
        asset.setVersionId("actual-version");
        OSSException absent = mock(OSSException.class);
        when(absent.getErrorCode()).thenReturn("NoSuchVersion");
        when(sdk.getObjectMetadata(any(GenericRequest.class))).thenThrow(absent);
        store.delete(Collections.singletonList(asset));
        ArgumentCaptor<DeleteVersionRequest> deletion = ArgumentCaptor.forClass(DeleteVersionRequest.class);
        verify(sdk).deleteVersion(deletion.capture());
        assertEquals("actual-version", deletion.getValue().getVersionId());
        verify(sdk, never()).deleteObject(anyString(), anyString());
        ArgumentCaptor<GenericRequest> check = ArgumentCaptor.forClass(GenericRequest.class);
        verify(sdk).getObjectMetadata(check.capture());
        assertEquals("actual-version", check.getValue().getVersionId());
    }

    @Test public void publicationSnapshotRejectsBilibiliBeforeHandoff() {
        PublicationPlan plan = new PublicationPlan();
        for (String type : new String[]{"BILI_WEB", "BILI_CLIENT", "unknown"}) {
            plan.setPlatforms(Collections.singletonList(type));
            try { plan.validate(); fail("unsupported publication accepted"); }
            catch (IllegalArgumentException expected) { }
        }
    }

    private CandidateObjectStore store(OSS sdk) throws Exception {
        AliyunOssUploadServiceImpl service = new AliyunOssUploadServiceImpl();
        set(service, "ossClient", sdk);
        set(service, "bucketName", "candidate-test");
        CandidateObjectStore store = new CandidateObjectStore();
        set(store, "oss", service);
        return store;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }
}
