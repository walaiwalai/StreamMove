package com.sh.engine.service.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.config.controller.SysController;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.manager.LocalCacheManager;
import com.sh.config.manager.StatusManager;
import com.sh.engine.processor.uploader.QuarkPanUploader;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.commons.io.IOUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.sh.engine.constant.UploadPlatformEnum.BAIDU_PAN;
import static com.sh.engine.constant.UploadPlatformEnum.QUARK_PAN;
import static org.junit.Assert.*;

public class AlistNetDiskCopyServiceImplTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    private final AlistNetDiskCopyServiceImpl service = new AlistNetDiskCopyServiceImpl();
    private final StatusManager status = new StatusManager();
    private final LocalCacheManager cache = new LocalCacheManager();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<String> replies = new ArrayList<>();
    private File video;
    private HttpServer server;
    private static final String EMPTY = "{\"total\":0,\"content\":null}";
    private static final String MATCH = "{\"total\":1,\"content\":[{\"name\":\"P 01.mp4\",\"is_dir\":false,\"size\":3}]}";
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
        inject("statusManager", status);
        cache.set("alist_token", "initial");
        status.lockRecordForSubmission(video.getParent(), QUARK_PAN.getType());
    }

    @After
    public void cleanUp() {
        server.stop(0);
        status.releaseRecordForSubmission(video.getParent());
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
        java.util.Collections.addAll(replies, responses);
    }

    @Test
    public void submitsOneSharedFileReauthenticatesAndRefreshesCloudBeforeSuccess() {
        enqueue("null", "[]", EMPTY, CREATED, "401", "{\"token\":\"fresh\"}", SUCCESS, MATCH, "null");
        service.copyFileToNetDisk(QUARK_PAN, video);
        assertTrue(calls.get(1).startsWith("GET /api/task/copy/undone "));
        String copy = calls.get(3);
        assertTrue(copy.startsWith("POST /api/fs/copy "));
        JSONObject payload = JSON.parseObject(copy.substring(copy.indexOf('{')));
        assertEquals("/本地存储/主播/场次", payload.getString("src_dir"));
        assertEquals("/夸克云盘/主播/场次", payload.getString("dst_dir"));
        assertEquals("P 01.mp4", payload.getJSONArray("names").getString(0));
        assertFalse(payload.getBooleanValue("overwrite"));
        assertTrue(calls.get(4).startsWith("POST /api/task/copy/info?tid=job1 "));
        assertTrue(calls.get(5).startsWith("POST /api/auth/login "));
        assertEquals(calls.get(4), calls.get(6));
        assertEquals("fresh", cache.get("alist_token"));
        assertTrue(calls.get(7).contains("\"refresh\":true"));
        assertTrue(status.printInfo().contains("stage=verified progress=100%"));
        service.renameFileSuffix(QUARK_PAN, video, "zip");
        assertTrue(calls.get(8).contains("/夸克云盘/主播/场次/P 01.mp4"));
        assertTrue(calls.get(8).contains("P 01.zip"));
    }

    @Test
    public void resumesOnlyExactSourceAndDestinationWithoutSubmittingAgain() {
        String name = "copy [/本地存储](/主播/场次/P 01.mp4) to [/夸克云盘](/主播/场次)";
        enqueue("null", "[{\"id\":\"other\",\"name\":\"" + name.replace("夸克云盘", "百度网盘")
                + "\"},{\"id\":\"job1\",\"name\":\"" + name + "\"}]", SUCCESS, MATCH);
        service.copyFileToNetDisk(QUARK_PAN, video);
        assertEquals(4, calls.size());
        assertTrue(calls.get(2).contains("info?tid=job1"));
    }

    @Test
    public void existingFileRequiresMatchingSize() {
        enqueue("null", "[]", MATCH);
        service.copyFileToNetDisk(QUARK_PAN, video);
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

    @Test
    public void noVideoOrEmptyFileCannotSucceed() throws Exception {
        assertFalse(new QuarkPanUploader().upload(folder.newFolder("empty").getPath()));
        Files.write(video.toPath(), new byte[0]);
        expectFailure();
        assertTrue(calls.isEmpty());
    }

    @Test
    public void interpretsObservedV4210SamplesWithoutPrematureCompletion() {
        OpenListCopyTask task = JSON.parseObject(SUCCESS, OpenListCopyTask.class);
        task.setState(1);
        task.setProgress(50.0);
        assertTrue(task.describe(QUARK_PAN).contains("preparing confirmedParts=0%"));
        assertTrue(task.describe(BAIDU_PAN).contains("taskProgress=50.00%"));
        task.setProgress(55.93747823507122);
        assertTrue(task.describe(QUARK_PAN).contains("confirmedParts=12.49%"));
        task.setProgress(97.49982588056972);
        assertFalse(task.describe(QUARK_PAN).contains("100%"));
        task.setProgress(98.5);
        assertEquals("stage=finalizing", task.describe(QUARK_PAN));
        task.setProgress(100.0);
        assertEquals("stage=finalizing", task.describe(BAIDU_PAN));
        task.setState(8);
        assertTrue(task.describe(QUARK_PAN).contains("retrying"));
        task.setState(0);
        assertTrue(task.describe(QUARK_PAN).contains("queued"));
    }

    @Test
    public void reportsRealPartBytesThroughStatusControllerAndPreservesInterrupt() throws Exception {
        try (RandomAccessFile sample = new RandomAccessFile(video, "rw")) {
            sample.setLength(33554555);
        }
        enqueue("null", "[]", EMPTY, CREATED,
                "{\"id\":\"job1\",\"state\":1,\"progress\":55.93747823507122,\"total_bytes\":33554555}");
        inject("statusManager", new StatusManager() {
            @Override
            public void updateUploadProgress(String path, String progress) {
                super.updateUploadProgress(path, progress);
                if (progress.contains("stage=uploading")) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try {
            expectFailure();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        SysController controller = new SysController();
        Field field = SysController.class.getDeclaredField("statusManager");
        field.setAccessible(true);
        field.set(controller, status);
        JSONObject request = new JSONObject();
        request.put("token", "sys-refresh");
        String snapshot = controller.getStatus(request);
        assertTrue(snapshot.contains("platform: QUARK_PAN"));
        assertTrue(snapshot.contains("file=P 01.mp4 task=job1 stage=uploading"));
        assertTrue(snapshot.contains("confirmedBytes=4194304 totalBytes=33554555"));
        status.releaseRecordForSubmission(video.getParent());
        assertFalse(controller.getStatus(request).contains("job1"));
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
    public void progressFollowsSubmissionLifetimeAndKeepsPlatform() {
        String path = video.getParent();
        status.updateUploadProgress(path, "file=P 01.mp4 stage=uploading taskProgress=20%");
        assertEquals(QUARK_PAN.getType(), status.getCurPlatform(path));
        assertTrue(status.printInfo().contains("file=P 01.mp4 stage=uploading taskProgress=20%"));
        status.releaseRecordForSubmission(path);
        status.updateUploadProgress(path, "stale");
        assertNull(status.getCurPlatform(path));
        assertFalse(status.printInfo().contains(path));
    }

    private void expectFailure() {
        try {
            service.copyFileToNetDisk(QUARK_PAN, video);
            fail("unexpected success");
        } catch (StreamerRecordException expected) {
            assertFalse(status.printInfo().contains("stage=verified"));
        }
    }
}
