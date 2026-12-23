package com.sh;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.constant.UploadPlatform;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.uploader.PublicationService;
import com.sh.common.service.WeComBotNotifier;
import com.sh.config.manager.StatusManager;
import com.sh.engine.model.RecordContext;
import com.sh.engine.processor.WorkUploadStageProcessor;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.repo.StreamerRepoService;
import com.sh.engine.model.Streamer;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.engine.model.bili.BiliWebSeasonCommand;
import com.sh.engine.processor.uploader.BiliWebUploader;
import com.sh.engine.delivery.RecordingObjectStore;
import com.sh.task.worker.RecordingDownloader;
import com.alibaba.fastjson.JSON;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.model.config.CommonParamKey;
import com.sh.common.utils.OkHttpClientUtil;
import com.sh.engine.model.bili.BiliWebVideoUploadCommand;
import com.sh.common.service.OssUploadService;
import com.sh.task.worker.HttpFileDownloader;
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

public class UposRecordingTest {
    private static final String JOB = String.join("", Collections.nCopies(64, "f"));
    private static final String ENDPOINT = "upos-fixture.bilivideo.com";
    private static final String TEST_AUTH = "temporary-test-authorization";
    private final RecordingObjectStore store = new RecordingObjectStore();
    private final OssUploadService oss = mock(OssUploadService.class);
    private final CommonParamCache cache = mock(CommonParamCache.class);
    private final RecordingDownloader downloader = new RecordingDownloader();
    private final AtomicInteger puts = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger merges = new AtomicInteger();
    private final byte[] video = new byte[]{1, 2, 3, 4, 5, 6};
    private final BiliWebUploader uploader = new BiliWebUploader();
    private final StreamerRepoService repo = mock(StreamerRepoService.class);
    private final StreamerConfig config = StreamerConfig.builder().name("test").build();
    private String login = "DedeUserID=123; SESSDATA=official; bili_jct=fixture;";
    private String path;
    private File source;
    private String expectedUploadCookie;
    private OkHttpClient uploads;
    private Field interceptors;
    private Object previous;
    private final BiliWebSeasonCommand season = mock(BiliWebSeasonCommand.class);
    private Field configs;
    private Object before;
    private OkHttpClient post;
    private Object old;
    private final AtomicInteger posts = new AtomicInteger();
    private final WorkUploadStageProcessor stage = new WorkUploadStageProcessor();
    private final RecordContext context = new RecordContext();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Before public void setup() throws Exception {
        set(store, "oss", oss);
        set(store, "biliWebUploader", uploader);
        set(store, "streamerRepoService", repo);
        set(uploader, "commonParamCache", cache);
        when(cache.get(CommonParamKey.BILI_COOKIES)).thenReturn(login);
        File directory = folder.newFolder("2026-12-22-00-00-00");
        path = directory.getAbsolutePath();
        new RecordingProgress().writeSelfToFile(path);
        source = new File(directory, "P01.mp4");
        Files.write(source.toPath(), video);
        Field client = OkHttpClientUtil.class.getDeclaredField("NO_REDIRECT");
        client.setAccessible(true);
        uploads = (OkHttpClient) client.get(null);
        assertFalse(uploads.followRedirects());
        interceptors = OkHttpClient.class.getDeclaredField("interceptors");
        interceptors.setAccessible(true);
        previous = interceptors.get(uploads);
        interceptors.set(uploads, Collections.<Interceptor>singletonList(this::uploadResponse));
        HttpFileDownloader http = new HttpFileDownloader();
        Field input = HttpFileDownloader.class.getDeclaredField("client");
        input.setAccessible(true);
        OkHttpClient direct = (OkHttpClient) input.get(http);
        assertFalse(direct.followRedirects());
        input.set(http, direct.newBuilder().addInterceptor(this::downloadResponse).build());
        set(downloader, "http", http);
    }

    @After public void restore() throws Exception {
        if (previous != null) { interceptors.set(uploads, previous); }
        if (old != null) { interceptors.set(post, old); }
        if (configs != null) {
            configs.set(null, before);
            StreamerInfoHolder.clear();
        }
    }

    private Response uploadResponse(Interceptor.Chain chain) throws IOException {
        Request request = chain.request();
        if ("member.bilibili.com".equals(request.url().host())) {
            assertEquals("/preupload", request.url().encodedPath());
            assertEquals("GET", request.method());
            assertEquals(expectedUploadCookie == null ? login : expectedUploadCookie, request.header("Cookie"));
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
            Path alternate = Paths.get(path, "BILI_WEB", source.getName());
            byte[] expected = expectedUploadCookie != null && Files.exists(alternate) ? Files.readAllBytes(alternate) : video;
            assertArrayEquals(Arrays.copyOfRange(expected, start, end), body.readByteArray());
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
        RecordingJob.Asset asset = store.uploadVideos(Collections.singletonList(source), config).get(0);
        assertEquals(TEST_AUTH, asset.getUposAuth());
        assertEquals(2, puts.get());
        assertEquals(1, merges.get());
        assertFalse(asset.toString().contains(TEST_AUTH));
        RecordingJob.Asset wire = JSON.parseObject(JSON.toJSONString(asset), RecordingJob.Asset.class);
        Path target = folder.getRoot().toPath().resolve("mac/P01.mp4");
        assertTrue(downloader.download(wire, target));
        assertEquals(2, reads.get());
        RecordingProgress status = RecordingProgress.loadFromFile(path);
        assertTrue(status.getFinishedPlatforms().isEmpty());
        assertNull(status.getBiliWebPostedAid());
        assertEquals("file", status.fetchRemoteVideoName("BILI_WEB", "P01.mp4"));
        verify(repo).updateTrafficGB("test", (float) video.length / 1024 / 1024 / 1024);
        assertArrayEquals(video, Files.readAllBytes(target));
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
        RecordingJob.Asset asset = store.uploadVideos(Collections.singletonList(source), config).get(0);
        Path target = folder.getRoot().toPath().resolve("mac/P01.mp4");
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

    @Test public void refusesCredentialsOnOtherHostsOrNonVideoAssets() throws Exception {
        RecordingJob.Asset asset = store.uploadVideos(Collections.singletonList(source), config).get(0);
        for (String invalid : Arrays.asList("https://upos-fixture.bilivideo.com.invalid/path",
                "https://example.org/path", "http://" + ENDPOINT + "/video", "https://" + ENDPOINT + ":8443/video")) {
            asset.setDownloadUrl(invalid);
            try { downloader.download(asset, folder.getRoot().toPath().resolve("dst")); fail("invalid host accepted"); }
            catch (IllegalArgumentException expected) { assertFalse(expected.getMessage().contains(TEST_AUTH)); }
        }
        assertEquals(0, reads.get());
        asset.setFilename(RecordingJob.DANMAKU_FILE);
        asset.setDownloadUrl("https://oss.example.test/file");
        try { asset.validateDownload(); fail("token accepted on OSS"); }
        catch (IllegalArgumentException expected) { assertFalse(expected.getMessage().contains(TEST_AUTH)); }
    }

    @Test public void onlyDanmakuGoesToOssAndNoDeletionIsRequested() throws Exception {
        when(cache.get(CommonParamKey.BILI_COOKIES)).thenReturn(null);
        try { store.uploadVideos(Collections.singletonList(source), config).get(0); fail("Missing login accepted"); }
        catch (StreamMoveException expected) { verifyZeroInteractions(oss); }
        File chat = folder.newFile(RecordingJob.DANMAKU_FILE);
        Files.write(chat.toPath(), "[]".getBytes());
        String key = "recordings/" + JOB + "/" + chat.getName();
        when(oss.uploadAndGetUrl(chat, key, 1440)).thenReturn("https://oss.example.test/file");
        RecordingJob.Asset asset = store.uploadDanmaku(JOB, folder.getRoot());
        asset.validateDownload();
        assertNull(asset.getUposAuth());
        verify(oss).uploadAndGetUrl(chat, key, 1440);
        verifyNoMoreInteractions(oss);
        assertEquals(0, merges.get());
    }

    @Test public void missingOrAmbiguousAccountSkipsDeliveryWithoutExposingCookies() throws Exception {
        for (String value : Arrays.asList("SESSDATA=unknown", "DedeUserID=456; DedeUserID=123")) {
            config.setCertainBiliCookies(value);
            try { store.uploadVideos(Collections.singletonList(source), config); fail(); }
            catch (IOException expected) { assertEquals(0, puts.get()); }
        }
        verifyZeroInteractions(repo);
    }

    @Test public void busyBiliSkipsDeliveryWithoutTakingAnotherPermit() throws Exception {
        java.util.concurrent.Semaphore slots = UploadPlatform.BILI_WEB.getUploadSlots();
        int available = slots.drainPermits();
        try {
            try { store.uploadVideos(Collections.singletonList(source), config); fail(); }
            catch (IOException expected) { assertEquals(0, puts.get()); }
            assertEquals(0, slots.availablePermits());
        } finally { slots.release(available); }
        verifyZeroInteractions(repo);
    }

    @Test public void partialFailurePreservesUploadedPartAndDoesNotRepeatIt() throws Exception {
        config.setUploadPlatforms(Collections.singletonList("BILI_WEB"));
        File missing = new File(path, "P02.mp4");
        for (int i = 0; i < 2; i++) {
            try { store.uploadVideos(Arrays.asList(source, missing), config); fail(); }
            catch (IOException expected) { assertEquals(1, merges.get()); }
        }
        RecordingProgress progress = RecordingProgress.loadFromFile(path);
        assertEquals("file", progress.fetchRemoteVideoName("BILI_WEB", "P01.mp4"));
        assertFalse(progress.isUpload("BILI_WEB", "P02.mp4"));
        assertFalse(progress.isFinishPost("BILI_WEB"));
        verify(repo).updateTrafficGB("test", (float) video.length / 1024 / 1024 / 1024);
        assertEquals(2, UploadPlatform.BILI_WEB.getUploadSlots().availablePermits());
        Files.write(missing.toPath(), video);
        preparePublication();
        expectedUploadCookie = login;
        context.getProcessedRecordFiles().put(path, Arrays.asList(source, missing));
        stage.processInternal(context);
        assertEquals(1, posts.get());
        assertEquals(2, merges.get());
        assertTrue(RecordingProgress.loadFromFile(path).isUpload("BILI_WEB", missing.getName()));
        verify(repo, times(2)).updateTrafficGB("test", (float) video.length / 1024 / 1024 / 1024);
    }

    @Test public void sameNamedPlatformVersionIsNotTheOriginal() throws Exception {
        config.setUploadPlatforms(Collections.singletonList("BILI_WEB"));
        Path alternate = Files.createDirectory(Paths.get(path, "BILI_WEB")).resolve("P01.mp4");
        Files.write(alternate, new byte[]{9});
        store.uploadVideos(Collections.singletonList(source), config);
        assertFalse(RecordingProgress.loadFromFile(path).isUpload("BILI_WEB", "P01.mp4"));
        preparePublication();
        expectedUploadCookie = login;
        stage.processInternal(context);
        assertEquals(1, posts.get());
        assertEquals(2, merges.get());
        assertEquals(1, RecordingProgress.loadFromFile(path).uploadedBytes("BILI_WEB", "P01.mp4"));
        login = "DedeUserID=456; SESSDATA=private; bili_jct=fixture;";
        config.setCertainBiliCookies(login);
        stage.processInternal(context);
        assertEquals(1, posts.get());
        assertFalse(RecordingProgress.loadFromFile(path).isFinishPost("BILI_WEB"));
        verify(repo).updateTrafficGB("test", (float) video.length / 1024 / 1024 / 1024);
        verify(repo).updateTrafficGB("test", 1f / 1024 / 1024 / 1024);
    }

    /** 一次合片同时供 Task 下载和正式发布，拒稿重试仍只发送投稿参数。 */
    @Test public void sharedOriginalPostsWithoutResendingMediaAndRejectsAnotherAccount() throws Exception {
        login = "DedeUserID=456; SESSDATA=private; bili_jct=fixture;";
        config.setCertainBiliCookies(login);
        config.setUploadPlatforms(Collections.singletonList("BILI_WEB"));
        RecordingJob.Asset asset = store.uploadVideos(Collections.singletonList(source), config).get(0);
        assertTrue(downloader.download(asset, folder.getRoot().toPath().resolve("mac/P01.mp4")));
        String saved = new String(Files.readAllBytes(Paths.get(path, "fileStatus.json")), java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(saved.contains(TEST_AUTH) || saved.contains("SESSDATA") || saved.contains(ENDPOINT));
        assertFalse(JSON.toJSONString(asset).contains("SESSDATA"));
        assertEquals(video.length, RecordingProgress.loadFromFile(path).uploadedBytes("BILI_WEB", "P01.mp4"));
        preparePublication();
        config.setCertainBiliCookies(null);
        stage.processInternal(context);
        assertEquals(0, posts.get());
        assertFalse(RecordingProgress.loadFromFile(path).isFinishPost("BILI_WEB"));
        login = "DedeUserID=456; SESSDATA=refreshed; bili_jct=fixture;";
        config.setCertainBiliCookies(login);
        stage.processInternal(context);
        assertEquals(1, posts.get());
        assertFalse(RecordingProgress.loadFromFile(path).isFinishPost("BILI_WEB"));
        stage.processInternal(context);
        assertTrue(RecordingProgress.loadFromFile(path).isFinishPost("BILI_WEB"));
        stage.processInternal(context);
        verify(repo).updateTrafficGB("test", (float) video.length / 1024 / 1024 / 1024);
        assertEquals(2, posts.get());
        assertEquals(2, puts.get());
        assertEquals(1, merges.get());
        assertEquals(Long.valueOf(42), RecordingProgress.loadFromFile(path).getBiliWebPostedAid());
    }

    @Test public void legacyPostedRecordingOnlyRetriesSeasonAndNeverReuploads() throws Exception {
        config.setUploadPlatforms(Collections.singletonList("BILI_WEB"));
        RecordingProgress legacy = new RecordingProgress();
        legacy.finishUpload("BILI_WEB", source.getName(), "file", video.length);
        legacy.setBiliWebPostedAid(42L);
        legacy.writeSelfToFile(path);
        preparePublication();
        stage.processInternal(context);
        assertTrue(RecordingProgress.loadFromFile(path).isFinishPost("BILI_WEB"));
        verify(season).addWorkToStreamerSeason(42L, login);
        assertEquals(0, posts.get());
        assertEquals(0, puts.get());
        verifyZeroInteractions(repo);
    }

    private void preparePublication() throws Exception {
        Field field = OkHttpClientUtil.class.getDeclaredField("CLIENT");
        field.setAccessible(true);
        post = (OkHttpClient) field.get(null);
        old = interceptors.get(post);
        configs = ConfigFetcher.class.getDeclaredField("name2StreamerMap");
        configs.setAccessible(true);
        before = configs.get(null);
        configs.set(null, Collections.singletonMap("test", config));
        Streamer streamer = new Streamer();
        streamer.setName("test");
        StreamerInfoHolder.addStreamer(streamer);
        interceptors.set(post, Collections.<Interceptor>singletonList(chain -> submission(chain.request())));
        set(uploader, "biliWebSeasonCommand", season);
        set(uploader, "weComBotNotifier", mock(WeComBotNotifier.class));
        PublicationService service = new PublicationService();
        set(service, "uploaders", Collections.singletonList(uploader));
        set(stage, "publicationService", service);
        set(stage, "streamerRepoService", repo);
        set(stage, "statusManager", new StatusManager());
        set(stage, "weComBotNotifier", mock(WeComBotNotifier.class));
        context.getProcessedRecordFiles().put(path, Collections.singletonList(source));
    }

    private Response submission(Request request) throws IOException {
        assertEquals("/x/vu/web/add/v3", request.url().encodedPath());
        assertEquals(login, request.header("Cookie"));
        Buffer body = new Buffer();
        request.body().writeTo(body);
        String payload = body.readUtf8();
        assertFalse(payload.contains(TEST_AUTH));
        assertEquals(context.getProcessedRecordFiles().get(path).size(), JSON.parseObject(payload).getJSONArray("videos").size());
        assertEquals("file", JSON.parseObject(payload).getJSONArray("videos").getJSONObject(0).getString("filename"));
        String reply = posts.incrementAndGet() == 1 ? "{\"code\":-1}" : "{\"code\":0,\"data\":{\"aid\":42}}";
        return response(request, 200, reply.getBytes());
    }

    @Test public void rejectedPreuploadCannotSendVideoToOss() throws Exception {
        interceptors.set(uploads, Collections.<Interceptor>singletonList(chain -> response(chain.request(), 403, video)));
        try { store.uploadVideos(Collections.singletonList(source), config).get(0); fail("Failed preupload accepted"); }
        catch (IOException | RuntimeException expected) { verifyZeroInteractions(oss); }
        assertEquals(0, puts.get());
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
