package com.sh.task.worker;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.utils.FileStoreUtil;
import okhttp3.mockwebserver.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import okio.Buffer;
import static org.junit.Assert.*;

public class RecordingDownloaderTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private MockWebServer server;
    private RecordingDownloader downloader;
    private RecordingJob.Asset asset;
    private Path target;

    @Before public void setup() throws Exception {
        server = new MockWebServer(); server.start();
        downloader = new RecordingDownloader();
        Field input = RecordingDownloader.class.getDeclaredField("http");
        input.setAccessible(true); input.set(downloader, new HttpFileDownloader());
        asset = new RecordingJob.Asset(); asset.setFilename(RecordingJob.DANMAKU_FILE);
        asset.setDownloadUrl(server.url("/candidate?signature=secret-test-value").toString());
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 60000);
        asset.setBytes(4);
        Path expected = temp.newFile("expected").toPath(); Files.write(expected, new byte[]{1, 2, 3, 4});
        asset.setSha256(FileStoreUtil.sha256(expected.toFile()));
        target = temp.getRoot().toPath().resolve("inputs").resolve(asset.getFilename());
    }

    @After public void close() throws Exception { server.shutdown(); }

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
        server.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[]{1, 2}), 1));
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-3/4")
                .setBody(new Buffer().write(new byte[]{3, 4})));
        assertTrue(downloader.download(asset, target));
        assertNull(server.takeRequest().getHeader("Range"));
        assertEquals("bytes=2-", server.takeRequest().getHeader("Range"));
        assertTrue(RecordingDownloader.valid(asset, target));
    }

    @Test public void wrongHashOrLengthNeverCommits() throws Exception {
        for (int i = 0; i < 2; i++) { server.enqueue(new MockResponse().setBody("wrong")); }
        assertFalse(downloader.download(asset, target));
        server.enqueue(new MockResponse().setBody("bad!"));
        assertFalse(downloader.download(asset, target));
        assertFalse(Files.exists(target));
    }

    @Test public void missingForbiddenAndExpiredInputsStopWithoutAnotherPoll() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404));
        assertFalse(downloader.download(asset, target));
        for (int i = 0; i < 2; i++) { server.enqueue(new MockResponse().setResponseCode(403)); }
        assertFalse(downloader.download(asset, target));
        asset.setDownloadExpiresAt(1);
        assertFalse(downloader.download(asset, target));
        assertEquals(3, server.getRequestCount());
    }

    @Test public void chunkedResponsesMustMatchTheDeclaredAssetLength() throws Exception {
        for (String body : new String[]{"abc", "abcde"}) {
            for (int i = 0; i < 2; i++) { server.enqueue(new MockResponse().setChunkedBody(body, 2)); }
            assertFalse(downloader.download(asset, target));
            assertFalse(Files.exists(target));
        }
        server.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[]{1, 2, 3, 4}), 2));
        assertTrue(downloader.download(asset, target));
        assertTrue(RecordingDownloader.valid(asset, target));
    }

    @Test public void doesNotFollowRedirectsOrLeakSignedAddress() throws Exception {
        for (int i = 0; i < 2; i++) {
            server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", server.url("/elsewhere")));
        }
        assertFalse(downloader.download(asset, target));
        assertEquals(2, server.getRequestCount());
        assertEquals("/candidate", server.takeRequest().getRequestUrl().encodedPath());
        assertEquals("/candidate", server.takeRequest().getRequestUrl().encodedPath());
    }
}
