package com.sh.engine.task.highlight;

import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.task.HttpInputs;
import okhttp3.mockwebserver.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import okio.Buffer;
import static org.junit.Assert.*;

public class CandidateDownloaderTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private MockWebServer server;
    private CandidateDownloader downloader;
    private HighlightJob.Asset asset;
    private Path target;

    @Before public void setup() throws Exception {
        server = new MockWebServer(); server.start();
        downloader = new CandidateDownloader();
        Field input = CandidateDownloader.class.getDeclaredField("http");
        input.setAccessible(true); input.set(downloader, new HttpInputs());
        asset = new HighlightJob.Asset(); asset.setFilename("candidate.bin");
        asset.setDownloadUrl(server.url("/candidate?signature=secret-test-value").toString());
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 60000);
        asset.setBytes(4);
        Path expected = temp.newFile("expected").toPath(); Files.write(expected, new byte[]{1, 2, 3, 4});
        asset.setSha256(FileStoreUtil.sha256(expected.toFile()));
        target = temp.getRoot().toPath().resolve("inputs/candidate.bin");
    }

    @After public void close() throws Exception { server.shutdown(); }

    @Test public void validatesAndAtomicallyCommitsBeforeReusingAnExpiredLocalInput() throws Exception {
        server.enqueue(new MockResponse().setBody(new Buffer().write(new byte[]{1, 2, 3, 4})));
        assertTrue(downloader.download(asset, target));
        assertTrue(CandidateDownloader.valid(asset, target));
        assertFalse(Files.exists(target.resolveSibling("candidate.bin.part")));
        asset.setDownloadExpiresAt(1);
        assertTrue(downloader.download(asset, target));
        assertEquals(1, server.getRequestCount());
    }

    @Test public void wrongHashOrLengthNeverCommits() throws Exception {
        server.enqueue(new MockResponse().setBody("wrong"));
        try { downloader.download(asset, target); fail("length mismatch accepted"); } catch (IOException expected) { }
        server.enqueue(new MockResponse().setBody("bad!"));
        try { downloader.download(asset, target); fail("checksum mismatch accepted"); } catch (IOException expected) { }
        assertFalse(Files.exists(target));
    }

    @Test public void missingAndExpiredInputsAreTerminalButPermissionsRemainRetryable() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404));
        assertFalse(downloader.download(asset, target));
        server.enqueue(new MockResponse().setResponseCode(403));
        try { downloader.download(asset, target); fail("permission failure treated as missing"); }
        catch (IOException expected) { assertFalse(expected.getMessage().contains("secret-test-value")); }
        asset.setDownloadExpiresAt(1);
        assertFalse(downloader.download(asset, target));
        assertEquals(2, server.getRequestCount());
    }

    @Test public void chunkedResponsesMustMatchTheDeclaredAssetLength() throws Exception {
        for (String body : new String[]{"abc", "abcde"}) {
            server.enqueue(new MockResponse().setChunkedBody(body, 2));
            try { downloader.download(asset, target); fail("Invalid chunked length accepted"); }
            catch (IOException expected) { assertFalse(expected.getMessage().contains("secret-test-value")); }
            assertFalse(Files.exists(target));
        }
        server.enqueue(new MockResponse().setChunkedBody(new Buffer().write(new byte[]{1, 2, 3, 4}), 2));
        assertTrue(downloader.download(asset, target));
        assertTrue(CandidateDownloader.valid(asset, target));
    }

    @Test public void doesNotFollowRedirectsOrLeakSignedAddress() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", server.url("/elsewhere")));
        try { downloader.download(asset, target); fail("redirect accepted"); }
        catch (IOException expected) { assertEquals("Input download HTTP status: 302", expected.getMessage()); }
        assertEquals(1, server.getRequestCount());
    }
}
