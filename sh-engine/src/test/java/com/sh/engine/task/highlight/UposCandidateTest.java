package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.model.config.CommonParamKey;
import com.sh.config.utils.OkHttpClientUtil;
import com.sh.engine.model.bili.BiliWebVideoUploadCommand;
import com.sh.engine.service.OssUploadService;
import com.sh.engine.task.HttpInputs;
import okhttp3.*;
import okio.Buffer;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class UposCandidateTest {
    private static final String JOB = String.join("", Collections.nCopies(64, "f"));
    private static final String ENDPOINT = "upos-fixture.bilivideo.com";
    private static final String TEST_AUTH = "temporary-test-authorization";
    private final CandidateObjectStore store = new CandidateObjectStore();
    private final OssUploadService oss = mock(OssUploadService.class);
    private final CommonParamCache cache = mock(CommonParamCache.class);
    private final CandidateDownloader downloader = new CandidateDownloader();
    private final AtomicInteger puts = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger merges = new AtomicInteger();
    private final byte[] video = new byte[]{1, 2, 3, 4, 5, 6};
    private File source;
    private String expectedUploadCookie;
    private OkHttpClient uploads;
    private Field interceptors;
    private Object previous;
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Before public void setup() throws Exception {
        set(store, "oss", oss);
        set(store, "commonParamCache", cache);
        set(store, "outbox", folder.getRoot().toPath().resolve("outbox"));
        when(cache.get(CommonParamKey.BILI_COOKIES)).thenReturn("fixture-cookie");
        source = folder.newFile("c001.mp4");
        Files.write(source.toPath(), video);
        Field client = OkHttpClientUtil.class.getDeclaredField("NO_REDIRECT");
        client.setAccessible(true);
        uploads = (OkHttpClient) client.get(null);
        assertFalse(uploads.followRedirects());
        interceptors = OkHttpClient.class.getDeclaredField("interceptors");
        interceptors.setAccessible(true);
        previous = interceptors.get(uploads);
        interceptors.set(uploads, Collections.<Interceptor>singletonList(this::uploadResponse));
        HttpInputs http = new HttpInputs();
        Field input = HttpInputs.class.getDeclaredField("client");
        input.setAccessible(true);
        OkHttpClient direct = (OkHttpClient) input.get(http);
        assertFalse(direct.followRedirects());
        input.set(http, direct.newBuilder().addInterceptor(this::downloadResponse).build());
        set(downloader, "http", http);
    }

    @After public void restore() throws Exception {
        if (previous != null) { interceptors.set(uploads, previous); }
    }

    private Response uploadResponse(Interceptor.Chain chain) throws IOException {
        Request request = chain.request();
        if ("member.bilibili.com".equals(request.url().host())) {
            assertEquals("/preupload", request.url().encodedPath());
            assertEquals("GET", request.method());
            assertEquals("fixture-cookie", request.header("Cookie"));
            return response(request, 200, ("{\"OK\":1,\"auth\":\"" + TEST_AUTH + "\",\"biz_id\":123,"
                    + "\"endpoint\":\"//" + ENDPOINT + "\",\"upos_uri\":\"upos://video/file.mp4\",\"chunk_size\":4}").getBytes());
        }
        assertEquals(ENDPOINT, request.url().host());
        assertEquals("/video/file.mp4", request.url().encodedPath());
        boolean init = request.url().queryParameterNames().contains("uploads");
        assertEquals(init ? null : expectedUploadCookie, request.header("Cookie"));
        assertEquals(TEST_AUTH, request.header("X-Upos-Auth"));
        if ("PUT".equals(request.method())) {
            int start = Integer.parseInt(request.url().queryParameter("start"));
            int end = Integer.parseInt(request.url().queryParameter("end"));
            Buffer body = new Buffer();
            request.body().writeTo(body);
            assertArrayEquals(Arrays.copyOfRange(video, start, end), body.readByteArray());
            puts.incrementAndGet();
        } else {
            assertEquals("POST", request.method());
            if (request.url().queryParameterNames().contains("uploads")) {
                return response(request, 200, "{\"upload_id\":\"fixture\"}".getBytes());
            }
            assertEquals("fixture", request.url().queryParameter("uploadId"));
            merges.incrementAndGet();
        }
        return response(request, 200, "{\"OK\":1}".getBytes());
    }

    private Response downloadResponse(Interceptor.Chain chain) {
        Request request = chain.request();
        assertEquals("GET", request.method());
        assertEquals(ENDPOINT, request.url().host());
        assertEquals(TEST_AUTH, request.header("X-Upos-Auth"));
        assertNull(request.header("Cookie"));
        return response(request, reads.incrementAndGet() == 1 ? 503 : 200, video);
    }

    private Response response(Request request, int status, byte[] bytes) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(status).body(ResponseBody.create(null, bytes)).build();
    }

    @Test public void uploadMergeAndReadOnlyUseTemporaryAuthorizationAfterPreupload() throws Exception {
        HighlightJob.Asset asset = store.upload(JOB, source);
        assertTrue(asset.viaUpos());
        assertEquals(2, puts.get());
        assertEquals(1, merges.get());
        store.authorize(Collections.singletonList(asset));
        assertFalse(asset.toString().contains(TEST_AUTH));
        assertFalse(JSON.toJSONString(asset.reference()).contains(TEST_AUTH));
        HighlightJob.Asset wire = JSON.parseObject(JSON.toJSONString(asset), HighlightJob.Asset.class);
        Path target = folder.getRoot().toPath().resolve("mac/c001.mp4");
        assertTrue(downloader.download(wire, target));
        assertEquals(2, reads.get());
        assertArrayEquals(video, Files.readAllBytes(target));
        store.delete(Collections.singletonList(asset.reference()));
        verifyZeroInteractions(oss);
    }

    @Test public void ordinaryUploadStillUsesItsOwnCookieAndReturnsThePublicationFilename() throws Exception {
        expectedUploadCookie = "fixture-cookie";
        BiliWebVideoUploadCommand command = new BiliWebVideoUploadCommand(source, expectedUploadCookie);
        assertEquals("file", command.upload().getServerFileName());
        assertEquals(2, puts.get());
        assertEquals(1, merges.get());
    }

    @Test public void expiredAndCorruptUposContentNeverBecomesAnAcceptedFile() throws Exception {
        HighlightJob.Asset asset = store.upload(JOB, source);
        Path target = folder.getRoot().toPath().resolve("mac/c001.mp4");
        long original = asset.getDownloadExpiresAt();
        asset.setDownloadExpiresAt(1);
        assertFalse(downloader.download(asset, target));
        assertEquals(0, reads.get());
        asset.setDownloadExpiresAt(original);
        video[0] = 0;
        assertFalse(downloader.download(asset, target));
        assertEquals(2, reads.get());
        assertFalse(Files.exists(target));
    }

    @Test public void unavailableLoginCacheFallsBackToOss() throws Exception {
        when(cache.get(CommonParamKey.BILI_COOKIES)).thenThrow(new IllegalStateException("unavailable"));
        HighlightJob.Asset asset = store.upload(JOB, source);
        assertFalse(asset.viaUpos());
        verify(oss).putImmutable(source, asset.getKey(), asset.getSha256());
        assertEquals(0, puts.get());
    }

    @Test public void refusesCredentialsOnOtherHostsOrNonVideoAssets() throws Exception {
        HighlightJob.Asset asset = store.upload(JOB, source);
        for (String invalid : Arrays.asList("https://upos-fixture.bilivideo.com.invalid/path",
                "https://example.org/path", "http://" + ENDPOINT + "/video", "https://" + ENDPOINT + ":8443/video")) {
            asset.setDownloadUrl(invalid);
            try { downloader.download(asset, folder.getRoot().toPath().resolve("dst")); fail("invalid host accepted"); }
            catch (IllegalArgumentException expected) { assertFalse(expected.getMessage().contains(TEST_AUTH)); }
        }
        assertEquals(0, reads.get());
        asset.setKey("candidates/" + JOB + "/c001.mp4");
        asset.setDownloadUrl("https://oss.example.test/file");
        try { asset.validateDownload(); fail("token accepted on OSS"); }
        catch (IllegalArgumentException expected) { assertFalse(expected.getMessage().contains(TEST_AUTH)); }
    }

    @Test public void missingLoginAndDanmakuUseOriginalOssWithoutPosting() throws Exception {
        when(cache.get(CommonParamKey.BILI_COOKIES)).thenReturn(null);
        File chat = folder.newFile("candidate-danmaku.json");
        Files.write(chat.toPath(), "[]".getBytes());
        for (File file : Arrays.asList(source, chat)) {
            HighlightJob.Asset asset = store.upload(JOB, file);
            assertFalse(asset.viaUpos());
            verify(oss).putImmutable(file, "candidates/" + JOB + "/" + file.getName(), asset.getSha256());
        }
        verify(cache, times(1)).get(CommonParamKey.BILI_COOKIES);
        assertEquals(0, merges.get());
    }

    @Test public void recoveryRefusesChangedFileAndOnlyUploadsAnIdenticalSource() throws Exception {
        HighlightJob.Asset asset = store.upload(JOB, source).reference();
        Files.write(source.toPath(), new byte[]{6, 5, 4, 3, 2, 1});
        try { store.recoverVideo(JOB, asset, source.toPath()); fail("unexpected replacement"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("changed")); }
        verifyZeroInteractions(oss);
        Files.write(source.toPath(), video);
        store.recoverVideo(JOB, asset, source.toPath());
        verify(oss).putImmutable(source, "candidates/" + JOB + "/c001.mp4", asset.getSha256());
        assertFalse(asset.viaUpos());
    }

    @Test public void rejectedPreuploadFallsBackWithoutSendingChunks() throws Exception {
        interceptors.set(uploads, Collections.<Interceptor>singletonList(chain -> response(chain.request(), 403, video)));
        HighlightJob.Asset asset = store.upload(JOB, source);
        assertFalse(asset.viaUpos());
        assertNull(asset.getUposAuth());
        verify(oss).putImmutable(source, "candidates/" + JOB + "/c001.mp4", asset.getSha256());
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
