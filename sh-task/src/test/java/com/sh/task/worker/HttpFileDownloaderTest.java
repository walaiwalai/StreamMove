package com.sh.task.worker;

import okhttp3.mockwebserver.*;
import org.junit.*;
import java.io.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Path;
import static org.junit.Assert.*;

public class HttpFileDownloaderTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private MockWebServer server;
    private HttpFileDownloader http;
    @Before public void setup() throws Exception { server = new MockWebServer(); server.start(); http = new HttpFileDownloader(); }
    @After public void close() throws Exception { server.shutdown(); }

    @Test public void missingFilesAreTerminalForRecordings() throws Exception {
        Path target = temporary.getRoot().toPath().resolve("missing.mp4");
        for (int status : new int[]{404, 410}) {
            server.enqueue(new MockResponse().setResponseCode(status));
            String url = server.url("/gone?token=private-value").toString();
            assertFalse(http.download(new okhttp3.Request.Builder().url(url).build(), target, 4));
            assertFalse(target.toFile().exists());
        }
    }

    @Test public void resumesBeyondTwoGiBAndRejectsAnyUnconfirmedRangeBeforeAppend() throws Exception {
        File partial = temporary.newFile();
        long offset = (1L << 31) + 17;
        try (RandomAccessFile file = new RandomAccessFile(partial, "rw")) { file.setLength(offset); }
        okhttp3.Request request = new okhttp3.Request.Builder().url(server.url("/recording")).build();
        String range = "bytes " + offset + "-" + (offset + 1) + "/" + (offset + 2);
        for (MockResponse invalid : new MockResponse[]{new MockResponse(), new MockResponse().setResponseCode(206),
                new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-1/2")}) {
            server.enqueue(invalid.setBody("xy"));
            try { http.download(request, partial.toPath(), offset + 2); fail("Invalid range accepted"); }
            catch (IOException expected) { assertEquals(offset, partial.length()); }
            assertEquals("bytes=" + offset + "-", server.takeRequest().getHeader("Range"));
        }
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", range).setBody("xy"));
        assertTrue(http.download(request, partial.toPath(), offset + 2));
        assertEquals(offset + 2, partial.length());
        try (RandomAccessFile file = new RandomAccessFile(partial, "r")) {
            file.seek(offset);
            assertEquals("xy", file.readLine());
        }
    }
}
