package com.sh.engine.service.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.manager.LocalCacheManager;
import com.sh.config.manager.StatusManager;
import com.sh.engine.processor.uploader.UploadRequest;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.commons.io.IOUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static com.sh.engine.constant.UploadPlatformEnum.BAIDU_PAN;
import static com.sh.engine.constant.UploadPlatformEnum.QUARK_PAN;
import static org.junit.Assert.*;

public class AlistNetDiskCopyServiceImplTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    private final AlistNetDiskCopyServiceImpl service = new AlistNetDiskCopyServiceImpl();
    private final LocalCacheManager cache = new LocalCacheManager();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<String> replies = new ArrayList<>();
    private File video;
    private HttpServer server;
    private static final String EMPTY = "{\"total\":0,\"content\":null}";
    private static final String MATCH = "{\"total\":1,\"content\":[{\"name\":\"P 01.mp4\",\"is_dir\":false,\"size\":3}]}";
    private static final String RENAMED = MATCH.replace("P 01.mp4", "P 01.zip");
    private static final String CREATED = "{\"tasks\":[{\"id\":\"job1\"}]}";
    private static final String SUCCESS = "{\"id\":\"job1\",\"state\":2,\"progress\":100,\"total_bytes\":3}";

    @Before
    public void setUp() throws Exception {
        video = new File(folder.newFolder("主播", "场次"), "P 01.mp4");
        Files.write(video.toPath(), new byte[]{1, 2, 3});
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/", this::respond);
        server.start();
        inject("host", "127.0.0.1");
        inject("port", String.valueOf(server.getAddress().getPort()));
        inject("username", "test");
        inject("password", "test");
        inject("videoSavePath", folder.getRoot().getPath());
        inject("localCacheManager", cache);
        cache.set("alist_token", "initial");
    }

    @After
    public void cleanUp() {
        server.stop(0);
        cache.delete("alist_token");
    }

    private void inject(String name, Object value) throws ReflectiveOperationException {
        Field field = service.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(service, value);
    }

    private void respond(HttpExchange exchange) throws IOException {
        String body = IOUtils.toString(exchange.getRequestBody(), StandardCharsets.UTF_8);
        int index = calls.size();
        calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + body);
        String reply = index < replies.size() ? replies.get(index) : "500";
        String json = reply.matches("[0-9]+") ? "{\"code\":" + reply + "}" : "{\"code\":200,\"data\":" + reply + "}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void enqueue(String... responses) {
        Collections.addAll(replies, responses);
    }

    @Test
    public void submitsOneSharedFileReauthenticatesAndRefreshesCloudBeforeSuccess() {
        enqueue("null", "[]", EMPTY, CREATED, "401", "{\"token\":\"fresh\"}", SUCCESS, MATCH, "null", RENAMED);
        assertEquals("P 01.zip", service.copyFileToNetDisk(QUARK_PAN, video, "发布主播", "zip"));
        assertTrue(calls.get(1).startsWith("GET /api/task/copy/undone "));
        String copy = calls.get(3);
        assertTrue(copy.startsWith("POST /api/fs/copy "));
        JSONObject payload = JSON.parseObject(copy.substring(copy.indexOf('{')));
        assertEquals("/本地存储/主播/场次", payload.getString("src_dir"));
        assertEquals("/夸克云盘/发布主播/场次", payload.getString("dst_dir"));
        assertEquals("P 01.mp4", payload.getJSONArray("names").getString(0));
        assertFalse(payload.getBooleanValue("overwrite"));
        assertTrue(calls.get(4).startsWith("POST /api/task/copy/info?tid=job1 "));
        assertTrue(calls.get(5).startsWith("POST /api/auth/login "));
        assertEquals(calls.get(4), calls.get(6));
        assertEquals("fresh", cache.get("alist_token"));
        assertTrue(calls.get(7).contains("\"refresh\":true"));
        assertTrue(calls.get(8).contains("/夸克云盘/发布主播/场次/P 01.mp4"));
        assertTrue(calls.get(8).contains("P 01.zip"));
    }

    @Test
    public void retriesOnlyTheRenameAndRecoversAfterLostSuccess() {
        enqueue("null", "[]", MATCH, "500", "null", "[]", MATCH, "null", RENAMED, "null", "[]", RENAMED);
        try {
            service.copyFileToNetDisk(QUARK_PAN, video, "主播", "zip");
            fail("Rejected rename accepted");
        } catch (StreamerRecordException expected) {
            assertTrue(calls.get(3).contains("/fs/rename"));
        }
        assertEquals("P 01.zip", service.copyFileToNetDisk(QUARK_PAN, video, "主播", "zip"));
        assertEquals("P 01.zip", service.copyFileToNetDisk(QUARK_PAN, video, "主播", "zip"));
        assertEquals(2, calls.stream().filter(call -> call.contains("/fs/rename")).count());
        assertFalse(calls.stream().anyMatch(call -> call.contains("/fs/copy")));
    }

    @Test
    public void conflictingFinalNamePreventsBothCopyAndRename() {
        enqueue("null", "[]", RENAMED.replace(":3", ":4"));
        try {
            service.copyFileToNetDisk(QUARK_PAN, video, "主播", "zip");
            fail("Conflicting final file accepted");
        } catch (StreamerRecordException expected) {
            assertEquals(3, calls.size());
        }
    }

    @Test
    public void renameResponseAloneCannotConfirmPublication() {
        enqueue("null", "[]", MATCH, "null", MATCH);
        try {
            service.copyFileToNetDisk(QUARK_PAN, video, "主播", "zip");
            fail("Missing renamed file accepted");
        } catch (StreamerRecordException expected) {
            assertEquals(5, calls.size());
        }
    }

    @Test
    public void resumesOnlyExactSourceAndDestinationWithoutSubmittingAgain() {
        String name = "copy [/本地存储](/主播/场次/P 01.mp4) to [/夸克云盘](/主播/场次)";
        enqueue("null", "[{\"id\":\"other\",\"name\":\"" + name.replace("夸克云盘", "百度网盘")
                + "\"},{\"id\":\"job1\",\"name\":\"" + name + "\"}]", SUCCESS, MATCH);
        service.copyFileToNetDisk(QUARK_PAN, video, "主播", null);
        assertEquals(4, calls.size());
        assertTrue(calls.get(2).contains("info?tid=job1"));
    }

    @Test
    public void existingFileRequiresMatchingSize() {
        enqueue("null", "[]", MATCH);
        service.copyFileToNetDisk(QUARK_PAN, video, "主播", null);
        assertEquals(3, calls.size());
    }

    @Test
    public void rejectsConflictWithoutOverwriting() {
        enqueue("null", "[]", MATCH.replace(":3", ":4"));
        expectFailure();
        assertEquals(3, calls.size());
    }

    @Test
    public void submittedAndEvenSucceededIsNotEnoughWithoutCloudFile() {
        enqueue("null", "[]", EMPTY, CREATED, SUCCESS, EMPTY);
        expectFailure();
        assertEquals(6, calls.size());
    }

    @Test
    public void terminalFailureNeverBecomesSuccessAtOneHundredPercent() {
        enqueue("null", "[]", EMPTY, CREATED, SUCCESS.replace("\"state\":2", "\"state\":7"));
        expectFailure();
        assertEquals(5, calls.size());
    }

    @Test
    public void missingTaskIdIsNotSuccess() {
        enqueue("null", "[]", EMPTY, "{\"tasks\":[]}");
        expectFailure();
        assertEquals(4, calls.size());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsUploadRequestWithoutVideos() {
        new UploadRequest(video.getParent(), Collections.emptyList(), null, null, "主播");
    }

    @Test
    public void emptyFileCannotSucceed() throws Exception {
        Files.write(video.toPath(), new byte[0]);
        expectFailure();
        assertTrue(calls.isEmpty());
    }

    @Test
    public void interpretsObservedV4210SamplesWithoutPrematureCompletion() {
        OpenListCopyTask task = JSON.parseObject(SUCCESS, OpenListCopyTask.class);
        task.setState(1);
        task.setProgress(50.0);
        assertEquals("stage=preparing confirmedParts=0% taskProgress=50.00%", task.describe(QUARK_PAN));
        assertEquals("stage=uploading taskProgress=50.00%", task.describe(BAIDU_PAN));
        task.setProgress(55.93747823507122);
        assertTrue(task.describe(QUARK_PAN).contains("confirmedParts=12.49%"));
        task.setProgress(97.49982588056972);
        assertFalse(task.describe(QUARK_PAN).contains("100%"));
        task.setProgress(98.5);
        assertEquals("stage=finalizing", task.describe(QUARK_PAN));
        task.setProgress(100.0);
        assertEquals("stage=finalizing", task.describe(BAIDU_PAN));
        task.setState(8);
        assertEquals("stage=retrying state=8", task.describe(QUARK_PAN));
        task.setState(0);
        assertTrue(task.describe(QUARK_PAN).contains("queued"));
    }

    @Test
    public void measuresOnlyConfirmedQuarkPartsOverActualPollInterval() {
        OpenListCopyTask previous = JSON.parseObject(SUCCESS, OpenListCopyTask.class);
        previous.setState(1);
        previous.setTotalBytes(132L * 1024 * 1024);
        previous.setProgress(61.875); // 已确认 25%
        OpenListCopyTask current = JSON.parseObject(SUCCESS, OpenListCopyTask.class);
        current.setState(1);
        current.setTotalBytes(previous.getTotalBytes());
        current.setProgress(85.625); // 已确认 75%
        long elapsed = TimeUnit.SECONDS.toNanos(12);
        assertEquals(" speed=5.5M/s", current.speed(QUARK_PAN, previous, elapsed));
        assertEquals(" speed=0.0M/s", current.speed(QUARK_PAN, current, elapsed));
        assertEquals("", current.speed(BAIDU_PAN, previous, elapsed));
        assertEquals("", current.speed(QUARK_PAN, null, elapsed));
        assertEquals("", previous.speed(QUARK_PAN, current, elapsed));
        previous.setState(8);
        assertEquals("", current.speed(QUARK_PAN, previous, elapsed));
        previous.setState(1);
        previous.setProgress(50.0);
        assertEquals("", current.speed(QUARK_PAN, previous, elapsed));
        current.setProgress(97.5);
        assertEquals("", current.speed(QUARK_PAN, current, elapsed));
    }

    @Test
    public void logsRealPartBytesAndPreservesInterrupt() throws Exception {
        try (RandomAccessFile sample = new RandomAccessFile(video, "rw")) {
            sample.setLength(33554555);
        }
        enqueue("null", "[]", EMPTY, CREATED,
                "{\"id\":\"job1\",\"state\":1,\"progress\":55.93747823507122,\"total_bytes\":33554555}");
        Logger logger = (Logger) LoggerFactory.getLogger(AlistNetDiskCopyServiceImpl.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                if (event.getFormattedMessage().contains("stage=uploading")) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        logs.start();
        logger.addAppender(logs);
        try {
            expectFailure();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            logger.detachAppender(logs);
            logs.stop();
        }
        String message = logs.list.get(0).getFormattedMessage();
        String progress = "stage=uploading confirmedParts=12.49% confirmedBytes=4194304";
        assertEquals("OpenList upload, platform: QUARK_PAN, file: " + video.getAbsolutePath()
                + ", progress: " + progress + ", totalSize: 32.00M", message);
    }

    @Test
    public void stopsOnRepeatedUnauthorizedWithoutResubmitting() {
        enqueue("null", "[]", EMPTY, CREATED, "401", "{\"token\":\"fresh\"}", "401");
        expectFailure();
        assertEquals(7, calls.size());
    }

    @Test
    public void refusesCanceledTaskAndMismatchedReportedSize() {
        enqueue("null", "[]", EMPTY, CREATED, SUCCESS.replace("\"state\":2", "\"state\":4"));
        expectFailure();
        enqueue("null", "[]", EMPTY, CREATED, SUCCESS.replace("\"total_bytes\":3", "\"total_bytes\":4"));
        expectFailure();
        assertEquals(10, calls.size());
    }

    @Test
    public void submissionOnlyTracksPlatformAndDirectoryUntilRelease() {
        StatusManager status = new StatusManager();
        String path = video.getParent();
        status.lockRecordForSubmission(path, QUARK_PAN.getType());
        try {
            assertEquals(QUARK_PAN.getType(), status.getCurPlatform(path));
            assertTrue(status.isPathOccupied(path, "主播"));
            assertTrue(status.printInfo().contains("platform: QUARK_PAN, path: " + path + "\n"));
        } finally {
            status.releaseRecordForSubmission(path);
        }
        assertNull(status.getCurPlatform(path));
        assertFalse(status.isPathOccupied(path, "主播"));
        assertFalse(status.printInfo().contains(path));
    }

    private void expectFailure() {
        try {
            service.copyFileToNetDisk(QUARK_PAN, video, "主播", null);
            fail("unexpected success");
        } catch (StreamerRecordException expected) {
            assertNotNull(expected.getErrorEnum());
        }
    }
}
