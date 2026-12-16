package com.sh.engine.task;

import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.GameFrameDetection;
import com.sh.engine.model.highlight.core.GameFrameDetection.LolFrameDetection;
import cn.hutool.extra.spring.SpringUtil;
import org.mockito.ArgumentMatchers;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import com.alibaba.fastjson.JSONObject;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.MapPropertySource;
import com.sh.engine.model.asr.AsrSegment;
import com.sh.engine.model.highlight.core.OcrTextDetection;
import com.sh.engine.service.*;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import org.junit.*;
import org.redisson.api.*;
import org.redisson.api.annotation.RInject;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** 通过显式路径启动隔离 Redis；不读取应用的任何 Redis 地址或凭据。 */
public class ComputeTasksIntegrationTest extends LocalRedisTest {
    private RedissonClient driverRedis;
    private RedissonClient workerRedis;
    private TaskClient client;
    private ComputeTaskWorkers workers;
    private AnnotationConfigApplicationContext context;
    private RedisProperties redis;
    private String env;

    @Before
    public void startNodes() {
        redis = new RedisProperties(); redis.setHost("127.0.0.1"); redis.setPort(port);
        env = "test-" + UUID.randomUUID();
        ComputeTaskConfiguration config = new ComputeTaskConfiguration();
        driverRedis = config.computeRedissonClient(redis);
        workerRedis = config.computeRedissonClient(redis);
        client = client(driverRedis, false);
        context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("ocrService", mock(OcrService.class));
        context.getBeanFactory().registerSingleton("asrService", mock(AsrService.class));
        context.getBeanFactory().registerSingleton("llmService", mock(LlmService.class));
        context.getBeanFactory().registerSingleton("ossUploadService", mock(OssUploadService.class));
        HttpInputs http = mock(HttpInputs.class);
        try { when(http.fileName(anyString())).thenAnswer(call -> new HttpInputs().fileName(call.getArgument(0))); }
        catch (IOException impossible) { throw new AssertionError(impossible); }
        context.getBeanFactory().registerSingleton("httpInputs", http);
        context.refresh();
        workers = TaskTestObjects.workers(
                client(workerRedis, true), context.getBeanFactory());
        workers.afterSingletonsInstantiated();
    }

    @After
    public void stopNodes() throws Exception {
        if (workers != null) { workers.destroy(); }
        if (workerRedis != null) { workerRedis.shutdown(); }
        if (driverRedis != null) { driverRedis.shutdown(); }
        if (context != null) { context.close(); }
    }

    @Test
    public void ossInputsAndTypedResultsRoundTripThroughExistingServices() throws Exception {
        OssUploadService oss = context.getBean(OssUploadService.class);
        HttpInputs http = context.getBean(HttpInputs.class);
        doAnswer(call -> { ((OutputStream) call.getArgument(1)).write(new byte[]{7, 8}); return null; })
                .when(http).read(anyString(), any(OutputStream.class));

        when(context.getBean(OcrService.class).recognize(any(byte[].class), anyString()))
                .thenReturn(Collections.singletonList(new OcrTextDetection("text", .9f, Arrays.asList(1, 2))));
        when(context.getBean(AsrService.class).transcribeAudio(any(File.class), eq(40))).thenAnswer(call -> {
            assertArrayEquals(new byte[]{7, 8}, Files.readAllBytes(((File) call.getArgument(0)).toPath()));
            return Collections.singletonList(AsrSegment.builder().startTime(40).endTime(42).text("speech")
                    .emotion("happy").event("Speech").build());
        });
        when(context.getBean(LlmService.class).chat(ArgumentMatchers.<List<Content>>any())).thenAnswer(call -> {
            assertEquals(3, ((List<?>) call.getArgument(0)).size());
            JSONObject result = new JSONObject(); result.put("finalResponse", "model result"); return result;
        });
        ComputeTasks tasks = TaskTestObjects.computeTasks(client, oss);
        List<List<OcrTextDetection>> recognized = tasks.recognizeBatch(Arrays.asList(new byte[]{1}, new byte[]{2}), Arrays.asList("one.jpg", "two.jpg"));
        assertEquals(2, recognized.size()); assertEquals("text", recognized.get(0).get(0).getText());
        Path audio = Files.createTempFile("typed-asr-", ".wav");
        try {
            Files.write(audio, new byte[]{7, 8});
            when(oss.uploadAndGetUrl(any(File.class), anyString())).thenReturn("https://download.example.test/one.wav");
            AsrSegment speech = tasks.transcribeAudio(audio.toFile(), 40).get(0);
            assertEquals(40, speech.getStartTime()); assertEquals("happy", speech.getEmotion()); assertEquals("Speech", speech.getEvent());
        } finally { Files.deleteIfExists(audio); }
        assertEquals("model result", tasks.chat(Arrays.asList(TextContent.from("review"),
                ImageContent.from("AQID", "image/jpeg"),
                ImageContent.from("AQID", "image/jpeg"))).getString("finalResponse"));
        verify(context.getBean(LlmService.class), never()).chatAsync(anyString(), any());
    }

    @Test
    public void gameFramesAndTypedRowsRoundTripInOrderWithoutOss() throws Exception {
        OssUploadService oss = context.getBean(OssUploadService.class);
        ComputeTasks tasks = TaskTestObjects.computeTasks(client, oss);
        OcrService ocr = context.getBean(OcrService.class);
        when(ocr.detectFrames(eq(HighlightGame.LOL), anyList())).thenAnswer(call -> {
            List<byte[]> images = call.getArgument(1);
            List<GameFrameDetection> frames = new ArrayList<>();
            for (byte[] image : images) {
                LolFrameDetection frame = new LolFrameDetection();
                frame.setGame(HighlightGame.LOL);
                frame.setKills((int) image[0]);
                frame.setKillFeed(Collections.singletonList(Arrays.asList(1, 2)));
                frames.add(frame);
            }
            return frames;
        });
        byte[] large = new byte[256 * 1024];
        large[0] = 7;
        List<GameFrameDetection> result = tasks.detectFrames(HighlightGame.LOL, Arrays.asList(large, new byte[]{9}));
        assertEquals(Integer.valueOf(7), ((LolFrameDetection) result.get(0)).getKills());
        assertEquals(Integer.valueOf(9), ((LolFrameDetection) result.get(1)).getKills());
        assertEquals(Arrays.asList(1, 2), ((LolFrameDetection) result.get(1)).getKillFeed().get(0));
        verify(ocr).detectFrames(eq(HighlightGame.LOL), anyList());
        verifyZeroInteractions(oss);
    }

    @Test
    public void inlineAndZipImageBatchesRoundTripThroughRedisInOrder() throws Exception {
        OssUploadService oss = context.getBean(OssUploadService.class);
        HttpInputs http = context.getBean(HttpInputs.class);
        Map<String, byte[]> objects = new ConcurrentHashMap<>();
        when(oss.uploadAndGetUrl(any(File.class), anyString())).thenAnswer(call -> {
            String url = "https://download.example.test/" + call.getArgument(1);
            objects.put(url, Files.readAllBytes(((File) call.getArgument(0)).toPath())); return url;
        });
        doAnswer(call -> { ((OutputStream) call.getArgument(1)).write(objects.get(call.getArgument(0))); return null; })
                .when(http).read(anyString(), any(OutputStream.class));
        when(context.getBean(OcrService.class).recognize(any(byte[].class), anyString())).thenAnswer(call ->
                Collections.singletonList(new OcrTextDetection(String.valueOf(((byte[]) call.getArgument(0))[0]), 1f, Collections.emptyList())));
        ComputeTasks tasks = TaskTestObjects.computeTasks(client, oss);
        List<byte[]> images = new ArrayList<>(); List<String> names = new ArrayList<>();
        for (int index = 0; index < 9; index++) { byte[] image = new byte[4096]; image[0] = (byte) index; images.add(image); names.add("same.jpg"); }
        List<List<OcrTextDetection>> inline = tasks.recognizeBatch(images, names);
        for (int index = 0; index < inline.size(); index++) { assertEquals(String.valueOf(index), inline.get(index).get(0).getText()); }
        verify(oss, never()).uploadAndGetUrl(any(File.class), anyString());
        byte[] large = new byte[32769]; large[0] = 40;
        List<List<OcrTextDetection>> packed = tasks.recognizeBatch(Arrays.asList(large, new byte[]{41}), Arrays.asList("same.jpg", "same.jpg"));
        assertEquals("40", packed.get(0).get(0).getText()); assertEquals("41", packed.get(1).get(0).getText());
        verify(oss).uploadAndGetUrl(any(File.class), anyString()); verify(http).read(anyString(), any(OutputStream.class));
        verify(oss, timeout(2000)).delete(anyString());
        assertTrue(client.executor(TaskType.OCR).getTaskIds().isEmpty());
    }

    @Test
    public void everyTypeIsAcquiredByItsOwnPoolAndFinishedTasksAreRemoved() throws Exception {
        String started = env + ":all-types-started", release = latch();
        driverRedis.getCountDownLatch(started).trySetCount(TaskType.values().length);
        Map<TaskType, RExecutorFuture<String>> submitted = new EnumMap<>(TaskType.class);
        try {
            for (TaskType type : TaskType.values()) {
                submitted.put(type, client.submit(type, new BlockingTask(started, release, null)));
            }
            assertTrue(driverRedis.getCountDownLatch(started).await(5, TimeUnit.SECONDS));
            for (Map.Entry<TaskType, RExecutorFuture<String>> entry : submitted.entrySet()) {
                assertTrue(client.executor(entry.getKey()).hasTask(entry.getValue().getTaskId()));
                assertEquals(1, client.executor(entry.getKey()).getTaskCount());
            }
        } finally {
            driverRedis.getCountDownLatch(release).countDown();
        }
        for (Map.Entry<TaskType, RExecutorFuture<String>> entry : submitted.entrySet()) {
            TaskType type = entry.getKey();
            String thread = client.result(entry.getValue(), Duration.ofSeconds(5));
            assertTrue(thread.startsWith("compute-" + type.name().toLowerCase(Locale.ROOT) + "-"));
            assertFalse(client.executor(type).hasTask(entry.getValue().getTaskId()));
            assertTrue(client.executor(type).getTaskIds().isEmpty());
            assertEquals(0, client.executor(type).getTaskCount());
        }
    }

    @Test
    public void busyOcrDoesNotOccupyOtherTypePools() throws Exception {
        String started = env + ":ocr-started", release = latch();
        driverRedis.getCountDownLatch(started).trySetCount(TaskType.OCR.getThreads());
        List<RExecutorFuture<String>> running = new ArrayList<>();
        for (int i = 0; i < TaskType.OCR.getThreads(); i++) {
            running.add(client.submit(TaskType.OCR, new BlockingTask(started, release, null)));
        }
        assertTrue(driverRedis.getCountDownLatch(started).await(5, TimeUnit.SECONDS));
        RExecutorFuture<String> second = client.submit(TaskType.OCR, new BlockingTask(null, null, null));
        assertTrue(client.result(client.submit(TaskType.ASR, new BlockingTask(null, null, null)), Duration.ofSeconds(3)).startsWith("compute-asr-"));
        assertFalse(second.isDone());
        driverRedis.getCountDownLatch(release).countDown();
        for (RExecutorFuture<String> task : running) {
            assertTrue(client.result(task, Duration.ofSeconds(3)).startsWith("compute-ocr-"));
        }
        assertTrue(client.result(second, Duration.ofSeconds(3)).startsWith("compute-ocr-"));
    }

    @Test
    public void waitTimeoutDoesNotCancelExecution() throws Exception {
        String started = latch(), release = latch();
        RExecutorFuture<String> task = client.submit(TaskType.ASR, new BlockingTask(started, release, null));
        assertTrue(driverRedis.getCountDownLatch(started).await(5, TimeUnit.SECONDS));
        try { client.result(task, Duration.ofMillis(20)); fail("timeout expected"); }
        catch (TimeoutException expected) { }
        assertFalse(task.isDone());
        CompletableFuture<String> next = client.resultAsync(task, Duration.ofSeconds(5));
        driverRedis.getCountDownLatch(release).countDown();
        assertTrue(next.get(5, TimeUnit.SECONDS).startsWith("compute-asr-"));
    }

    @Test
    public void executionTimeoutInterruptsCooperativeTask() throws Exception {
        String started = latch(), release = latch(), finished = latch();
        // 单独验证 SDK 的短超时，不为测试给生产参数增加可变入口。
        String name = env + ":short-timeout";
        RScheduledExecutorService executor = workerRedis.getExecutorService(name);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            executor.registerWorkers(WorkerOptions.defaults().workers(1).executorService(pool).taskTimeout(1, TimeUnit.SECONDS));
            RExecutorFuture<String> task = driverRedis.getExecutorService(name)
                    .submitAsync(new BlockingTask(started, release, finished));
            assertTrue(driverRedis.getCountDownLatch(started).await(5, TimeUnit.SECONDS));
            try { client.result(task, Duration.ofSeconds(5)); fail("execution timeout expected"); }
            catch (CancellationException | ExecutionException expected) { }
            assertTrue(driverRedis.getCountDownLatch(finished).await(5, TimeUnit.SECONDS));
        } finally { executor.deregisterWorkers(); pool.shutdownNow(); }
    }

    @Test
    public void serviceFailureIsNotReportedAsEmptySuccess() throws Exception {
        OssUploadService oss = context.getBean(OssUploadService.class);
        HttpInputs http = context.getBean(HttpInputs.class);
        doThrow(new IOException("download rejected")).when(http).read(anyString(), any(OutputStream.class));
        RExecutorFuture<List<List<OcrTextDetection>>> task = client.submit(TaskType.OCR, new ComputeTasks.OcrTask(new ComputeTasks.ImageBatch(Collections.singletonList("failed.jpg"), null, "https://download.example.test/failed.zip")));
        try { client.result(task, Duration.ofSeconds(5)); fail("failure expected"); }
        catch (ExecutionException expected) { assertNotNull(expected.getCause()); }
        assertFalse(client.executor(TaskType.OCR).hasTask(task.getTaskId()));
        assertEquals(0, client.executor(TaskType.OCR).getTaskCount());
    }

    @Test
    public void driverDoesNotRegisterWorkersAndTaskDoesNotSubmit() throws Exception {
        ComputeTaskWorkers driver = TaskTestObjects.workers(client, context.getBeanFactory());
        driver.afterSingletonsInstantiated(); driver.destroy();
        assertFalse(client.executor(TaskType.OCR).isShutdown());
        TaskClient task = client(workerRedis, true);
        try { task.submit(TaskType.ASR, new BlockingTask(null, null, null)); fail("recursive submission allowed"); }
        catch (IllegalStateException expected) { }
    }

    @Test
    public void stoppingOneWorkerNodeLeavesOtherNodeUsable() throws Exception {
        RedissonClient another = new ComputeTaskConfiguration().computeRedissonClient(redis);
        ComputeTaskWorkers other = TaskTestObjects.workers(
                client(another, true), context.getBeanFactory());
        try {
            other.afterSingletonsInstantiated(); workers.destroy();
            assertFalse(client.executor(TaskType.ASR).isShutdown());
            assertTrue(client.result(client.submit(TaskType.ASR, new BlockingTask(null, null, null)), Duration.ofSeconds(5)).startsWith("compute-asr-"));
        } finally { other.destroy(); another.shutdown(); }
    }

    @Test
    public void expiredTaskIsSkippedWhenWorkerArrivesLater() throws Exception {
        workers.destroy();
        String started = latch();
        RScheduledExecutorService executor = client.executor(TaskType.ASR);
        RExecutorFuture<String> task = executor.submit(new BlockingTask(started, null, null), 1, TimeUnit.SECONDS);
        assertTrue("Task must be enqueued before checking expiration", executor.hasTask(task.getTaskId()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (executor.hasTask(task.getTaskId()) && System.nanoTime() < deadline) { Thread.sleep(10); }
        workers.afterSingletonsInstantiated();
        assertFalse(executor.hasTask(task.getTaskId()));
        assertEquals(1, driverRedis.getCountDownLatch(started).getCount());
    }

    @Test
    public void existingLettuceClientStillConnectsWithAlignedNetty() {
        LettuceConnectionFactory lettuce = new LettuceConnectionFactory("127.0.0.1", port);
        lettuce.afterPropertiesSet();
        RedisConnection connection = lettuce.getConnection();
        try {
            assertEquals("PONG", connection.ping());
        } finally { connection.close(); lettuce.destroy(); }
    }

    private TaskClient client(RedissonClient redis, boolean taskMode) {
        StandardEnvironment environment = new StandardEnvironment();
        Map<String, Object> values = new HashMap<>();
        values.put("streammove.mode", taskMode ? "task" : "driver");
        environment.getPropertySources().addFirst(new MapPropertySource("compute-test", values));
        ApplicationContext previous = SpringUtil.getApplicationContext();
        try (StaticApplicationContext roleContext = new StaticApplicationContext()) {
            roleContext.setEnvironment(environment);
            new SpringUtil().setApplicationContext(roleContext);
            return TaskTestObjects.client(redis);
        } finally {
            new SpringUtil().setApplicationContext(previous);
        }
    }

    private String latch() {
        String key = env + ":" + UUID.randomUUID();
        driverRedis.getCountDownLatch(key).trySetCount(1); return key;
    }

    public static class BlockingTask implements Callable<String>, Serializable {
        private static final long serialVersionUID = 1L;
        private final String started, release, finished;
        @RInject private transient RedissonClient redis;
        public BlockingTask(String started, String release, String finished) {
            this.started = started; this.release = release; this.finished = finished;
        }
        @Override public String call() throws Exception {
            if (started != null) { redis.getCountDownLatch(started).countDown(); }
            try {
                if (release != null) { redis.getCountDownLatch(release).await(); }
                return Thread.currentThread().getName();
            } finally {
                if (finished != null) { redis.getCountDownLatch(finished).countDown(); }
            }
        }
    }
}
