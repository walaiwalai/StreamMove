package com.sh.engine.task;

import okhttp3.mockwebserver.*;
import org.junit.*;
import java.io.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Path;
import okio.Buffer;
import static org.junit.Assert.*;

public class HttpInputsTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private MockWebServer server;
    private HttpInputs http;
    @Before public void setup() throws Exception { server = new MockWebServer(); server.start(); http = new HttpInputs(); }
    @After public void close() throws Exception { server.shutdown(); }

    @Test public void signatureDoesNotEnterFilenameOrImageContent() throws Exception {
        String url = server.url("/image.png?signature=private-value").toString();
        assertEquals("image.png", http.fileName(url));
        server.enqueue(new MockResponse().setBody(new Buffer().write(new byte[]{1, 2, 3})));
        ByteArrayOutputStream output = new ByteArrayOutputStream(); http.read(url, output);
        assertArrayEquals(new byte[]{1, 2, 3}, output.toByteArray());
    }

    @Test public void missingFilesAreTerminalOnlyForFileDownloads() throws Exception {
        Path target = temporary.getRoot().toPath().resolve("missing.mp4");
        for (int status : new int[]{404, 410}) {
            server.enqueue(new MockResponse().setResponseCode(status));
            String url = server.url("/gone?token=private-value").toString();
            assertFalse(http.download(url, target, 4));
            assertFalse(target.toFile().exists());
            server.enqueue(new MockResponse().setResponseCode(status));
            try { http.read(url, new ByteArrayOutputStream()); fail("Missing compute input silently accepted"); }
            catch (IOException expected) { assertTrue(expected.getMessage().contains(String.valueOf(status))); }
        }
    }

    @Test public void oversizedAndRedirectedInputsFailBeforeOutput() throws Exception {
        server.enqueue(new MockResponse().setBody("x").setHeader("Content-Length", HttpInputs.MAX_COMPUTE_INPUT_BYTES + 1));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try { http.read(server.url("/oversized?signature=private-value").toString(), output); fail("oversized input accepted"); }
        catch (IOException expected) { assertFalse(expected.getMessage().contains("private-value")); }
        assertEquals(0, output.size());
        server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", server.url("/redirected")));
        try { http.read(server.url("/input").toString(), output); fail("redirect followed"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("302")); }
        assertEquals(2, server.getRequestCount());
    }
}
