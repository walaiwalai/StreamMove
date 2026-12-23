package com.sh.task.worker;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.utils.FileStoreUtil;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.mockwebserver.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import okio.Buffer;
import static org.junit.Assert.*;

public class RecordingDownloaderTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    private MockWebServer server;
    private RecordingDownloader downloader;
    private RecordingJob.Asset asset;
    private Path target;
    private final HttpFileDownloader http = new HttpFileDownloader();
    private final List<Request> requests = new ArrayList<>();
    private static final String DOMESTIC = "upos-cs-upcdntx.bilivideo.com";
    private static final String ORIGINAL = "upos-test.bilivideo.com";

    @Before public void setup() throws Exception {
        server = new MockWebServer(); server.start();
        downloader = new RecordingDownloader();
        Field input = RecordingDownloader.class.getDeclaredField("http");
        input.setAccessible(true); input.set(downloader, http);
        setHost(DOMESTIC);
        asset = new RecordingJob.Asset(); asset.setFilename(RecordingJob.DANMAKU_FILE);
        asset.setDownloadUrl(server.url("/candidate?signature=secret-test-value").toString());
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 60000);
        asset.setBytes(4);
        Path expected = temp.newFile("expected").toPath(); Files.write(expected, new byte[]{1, 2, 3, 4});
        asset.setSha256(FileStoreUtil.sha256(expected.toFile()));
        target = temp.getRoot().toPath().resolve("inputs").resolve(asset.getFilename());
    }

    @After public void close() throws Exception { server.shutdown(); }

    private void setHost(String host) throws Exception {
        Field field = RecordingDownloader.class.getDeclaredField("downloadHost");
        field.setAccessible(true);
        field.set(downloader, host);
    }

    /** 记录真实请求构造结果，只在测试客户端把传输转往本地服务器。 */
    private void video() throws Exception {
        asset.setFilename("P02.mp4");
        target = target.resolveSibling(asset.getFilename());
        asset.setDownloadUrl("https://" + ORIGINAL + "/video/a%2Fb.mp4");
        asset.setUposAuth("test-auth");
        Field field = HttpFileDownloader.class.getDeclaredField("client");
        field.setAccessible(true);
        OkHttpClient client = (OkHttpClient) field.get(http);
        field.set(http, client.newBuilder().addInterceptor(chain -> {
            Request request = chain.request();
            requests.add(request);
            assertEquals("/video/a%2Fb.mp4", request.url().encodedPath());
            assertTrue(request.url().isHttps());
            assertEquals("test-auth", request.header("X-Upos-Auth"));
            assertNull(request.header("Cookie"));
            return chain.proceed(request.newBuilder().url(server.url("/fixture")).build());
        }).build());
    }

    @Test public void prefersDomesticThenResumesAtOriginalWithoutChangingDelivery() throws Exception {
        video();
        String url = asset.getDownloadUrl();
        verifyResumeAfterInterruption();
        assertEquals(DOMESTIC, requests.get(0).url().host());
        assertEquals(ORIGINAL, requests.get(1).url().host());
        assertEquals(url, asset.getDownloadUrl());
    }

    @Test public void rejectedOrCorruptDomesticResponseFallsBackToOriginal() throws Exception {
        video();
        for (MockResponse failure : new MockResponse[]{new MockResponse().setResponseCode(403),
                new MockResponse().setResponseCode(404), new MockResponse().setBody("bad!")}) {
            requests.clear();
            server.enqueue(failure);
            server.enqueue(new MockResponse().setBody(new Buffer().write(new byte[]{1, 2, 3, 4})));
            assertTrue(downloader.download(asset, target));
            assertTrue(RecordingDownloader.valid(asset, target));
            assertEquals(DOMESTIC, requests.get(0).url().host());
            assertEquals(ORIGINAL, requests.get(1).url().host());
            assertNull(requests.get(1).header("Range"));
            Files.delete(target);
        }
    }

    @Test public void invalidPreferredHostNeverReceivesAuthorization() throws Exception {
        video();
        setHost(DOMESTIC + ".invalid");
        server.enqueue(new MockResponse().setBody(new Buffer().write(new byte[]{1, 2, 3, 4})));
        assertTrue(downloader.download(asset, target));
        assertEquals(1, requests.size());
        assertEquals(ORIGINAL, requests.get(0).url().host());
    }

    @Test public void temporaryFailureKeepsPartialForNextPoll() throws Exception {
        resumeNextPoll(503);
    }

    @Test public void rejectedFallbackDoesNotDiscardInterruptedDomesticDownload() throws Exception {
        resumeNextPoll(403);
    }

    private void resumeNextPoll(int fallbackStatus) throws Exception {
        video();
        server.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[]{1, 2}), 1));
        server.enqueue(new MockResponse().setResponseCode(fallbackStatus));
        try { downloader.download(asset, target); fail("Expected retryable download failure"); }
        catch (IOException expected) { assertFalse(Files.exists(target)); }
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-3/4")
                .setBody(new Buffer().write(new byte[]{3, 4})));
        assertTrue(downloader.download(asset, target));
        assertEquals("bytes=2-", requests.get(2).header("Range"));
        assertEquals(DOMESTIC, requests.get(2).url().host());
        assertTrue(RecordingDownloader.valid(asset, target));
    }

    @Test public void validatesAndAtomicallyCommitsBeforeReusingAnExpiredLocalInput() throws Exception {
        server.enqueue(new MockResponse().setBody(new Buffer().write(new byte[]{1, 2, 3, 4})));
        assertTrue(downloader.download(asset, target));
        assertTrue(RecordingDownloader.valid(asset, target));
        assertFalse(Files.exists(target.resolveSibling(asset.getFilename() + ".part")));
        asset.setDownloadExpiresAt(1);
        assertTrue(downloader.download(asset, target));
        assertEquals(1, server.getRequestCount());
    }

    @Test public void resumesFromPreviousProcessAndChecksWholeDigest() throws Exception {
        Path partial = Files.createDirectories(target.getParent()).resolve(asset.getFilename() + ".part");
        Files.write(partial, new byte[]{1, 2});
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-3/4")
                .setBody(new Buffer().write(new byte[]{3, 4})));
        assertTrue(downloader.download(asset, target));
        assertEquals("bytes=2-", server.takeRequest().getHeader("Range"));
        assertTrue(RecordingDownloader.valid(asset, target));
        assertFalse(Files.exists(partial));
    }

    @Test public void interruptedBodyRetriesOnlyTheRemainder() throws Exception {
        verifyResumeAfterInterruption();
    }

    private void verifyResumeAfterInterruption() throws Exception {
        server.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[]{1, 2}), 1));
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-3/4")
                .setBody(new Buffer().write(new byte[]{3, 4})));
        assertTrue(downloader.download(asset, target));
        RecordedRequest first = server.takeRequest();
        assertNull(first.getHeader("Range"));
        if (RecordingJob.DANMAKU_FILE.equals(asset.getFilename())) { assertNull(first.getHeader("X-Upos-Auth")); }
        assertEquals("bytes=2-", server.takeRequest().getHeader("Range"));
        assertTrue(RecordingDownloader.valid(asset, target));
    }

    @Test public void wrongHashOrLengthNeverCommits() throws Exception {
        server.enqueue(new MockResponse().setBody("wrong"));
        assertFalse(downloader.download(asset, target));
        server.enqueue(new MockResponse().setBody("bad!"));
        assertFalse(downloader.download(asset, target));
        assertFalse(Files.exists(target));
    }

    @Test public void missingForbiddenAndExpiredInputsStopWithoutAnotherPoll() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404));
        assertFalse(downloader.download(asset, target));
        server.enqueue(new MockResponse().setResponseCode(403));
        assertFalse(downloader.download(asset, target));
        asset.setDownloadExpiresAt(1);
        assertFalse(downloader.download(asset, target));
        assertEquals(2, server.getRequestCount());
    }

    @Test public void chunkedResponsesMustMatchTheDeclaredAssetLength() throws Exception {
        server.enqueue(new MockResponse().setChunkedBody("abc", 2));
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3-3/4")
                .setChunkedBody("de", 1));
        assertFalse(downloader.download(asset, target));
        assertFalse(Files.exists(target));
        server.enqueue(new MockResponse().setChunkedBody("abcde", 2));
        assertFalse(downloader.download(asset, target));
        assertFalse(Files.exists(target));
        server.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[]{1, 2, 3, 4}), 2));
        assertTrue(downloader.download(asset, target));
        assertTrue(RecordingDownloader.valid(asset, target));
    }

    @Test public void doesNotFollowRedirectsOrLeakSignedAddress() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", server.url("/elsewhere")));
        assertFalse(downloader.download(asset, target));
        assertEquals(1, server.getRequestCount());
        assertEquals("/candidate", server.takeRequest().getRequestUrl().encodedPath());
    }
}
