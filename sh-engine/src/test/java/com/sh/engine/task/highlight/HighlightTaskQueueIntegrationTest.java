package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.HighlightReviewPolicy;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import com.sh.engine.task.LocalRedisTest;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.mockito.Mockito.*;
import org.redisson.api.*;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import java.lang.reflect.Field;
import java.util.*;
import static org.junit.Assert.*;

public class HighlightTaskQueueIntegrationTest extends LocalRedisTest {
    @Test public void pendingJobDoesNotPreventReceivingAnotherJob() throws Exception {
        HighlightJob first = job(), second = job();
        second.setJobId(String.join("", Collections.nCopies(64, "c")));
        assertTrue(queue.submit(first));
        assertTrue(queue.submit(second));
        assertEquals(2, queue.requests().size());
        Set<String> keys = new HashSet<>();
        redis.getKeys().getKeys().forEach(keys::add);
        assertEquals(new HashSet<>(Arrays.asList("sm:highlights:delivery:ready", "sm:highlights:delivery:requests")), keys);
        queue.requests().remove(second.getJobId());
        assertEquals(Collections.singleton(first.getJobId()), queue.requests().readAllKeySet());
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

    private RedissonClient redis;
    private HighlightTaskQueue queue;
    private final TaskLocalFiles files = new TaskLocalFiles();
    private final RecordingDownloader downloader = mock(RecordingDownloader.class);
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Before public void connect() throws Exception {
        RedisProperties settings = new RedisProperties();
        settings.setHost("127.0.0.1");
        settings.setPort(port);
        redis = new HighlightQueueConfiguration().highlightRedisClient(settings);
        queue = queue();
        queue.heartbeat();
    }

    @After public void cleanup() {
        if (redis != null) { redis.shutdown(); }
    }

    @Test public void restartRecoversPendingAndCompletedHistoryDoesNotConsumeCapacity() throws Exception {
        queue.unavailable();
        assertFalse(queue.isReady());
        assertFalse(queue.submit(job()));
        assertTrue(queue.requests().isEmpty());
        queue.heartbeat();
        assertTrue(queue.requests().isEmpty());
        assertTrue(queue.isReady());
        HighlightJob job = job();
        assertTrue(queue.submit(job));
        assertTrue(queue.submit(job));
        HighlightTaskQueue restarted = queue();
        assertEquals(Collections.singleton(job.getJobId()), restarted.requests().readAllKeySet());
        String payload = restarted.requests().get(job.getJobId());
        assertEquals("temp-token", JSON.parseObject(payload, HighlightJob.class).assets().get(0).getUposAuth());
        assertTrue(restarted.requests().remove(job.getJobId(), payload));
        assertTrue(queue.requests().isEmpty());
        job = job();
        assertTrue(queue.submit(job));
        for (int i = 1; i < 8; i++) {
            HighlightJob extra = job();
            extra.setJobId(String.format("%064x", i));
            assertTrue(queue.submit(extra));
        }
        HighlightJob other = job();
        other.setJobId(String.join("", Collections.nCopies(64, "c")));
        assertTrue(queue.full());
        assertFalse(queue.submit(other));
        assertTrue(queue.submit(job));
    }

    private void receive() throws Exception {
        HighlightTaskLifecycle lifecycle = new HighlightTaskLifecycle();
        set(files, "root", temp.getRoot().toPath().resolve(".highlight-tasks"));
        HighlightTaskHandler handler = new HighlightTaskHandler();
        set(handler, "localFiles", files);
        set(handler, "downloader", downloader);
        set(lifecycle, "queue", queue);
        set(lifecycle, "handler", handler);
        set(lifecycle, "localFiles", files);
        Method receive = HighlightTaskLifecycle.class.getDeclaredMethod("receive");
        receive.setAccessible(true);
        receive.invoke(lifecycle);
    }

    @Test public void expiredRequestsReleaseCapacityEvenWhenDiskOrDirectoryBlocksIntake() throws Exception {
        Path root = temp.getRoot().toPath();
        HighlightJob large = job(), occupied = job();
        large.getVideos().get(0).setBytes(Files.getFileStore(root).getTotalSpace());
        occupied.setJobId(String.format("%064x", 1));
        occupied.setStreamerName("another");
        Path record = root.resolve(occupied.getStreamerName()).resolve(occupied.getRecordedAt());
        Path original = Files.write(Files.createDirectories(record).resolve("P01.mp4"), new byte[]{1});
        for (HighlightJob request : Arrays.asList(large, occupied)) {
            request.getVideos().get(0).setDownloadExpiresAt(1);
            assertTrue(queue.submit(request));
        }
        receive();
        assertTrue(queue.requests().isEmpty());
        assertTrue(files.received(large.getJobId()));
        assertTrue(files.received(occupied.getJobId()));
        assertTrue(files.pending().isEmpty());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(original));
        verifyZeroInteractions(downloader);
    }

    @Test public void invalidRecordingsAndDirectoryNamesDoNotConsumeQueueCapacity() throws Exception {
        HighlightJob missingVideo = job(), missingSource = job(), invalidName = job();
        missingVideo.setVideos(Collections.singletonList(null));
        missingSource.getVideos().get(0).setFilename("../P01.mp4");
        invalidName.setStreamerName("../other");
        int index = 0;
        for (HighlightJob invalid : Arrays.asList(missingVideo, missingSource, invalidName)) {
            invalid.setJobId(String.format("%064x", ++index));
            queue.requests().put(invalid.getJobId(), JSON.toJSONString(invalid));
        }
        receive();
        assertEquals(0, queue.requests().size());
        verifyZeroInteractions(downloader);
    }

    @Test public void expiredRequestsCannotStayBlockedByUnsafeRecordingOrStagingDirectories() throws Exception {
        Path root = temp.getRoot().toPath();
        HighlightJob linked = job(), staging = job(), blocked = job();
        staging.setJobId(String.format("%064x", 1));
        staging.setStreamerName("another");
        blocked.setJobId(String.format("%064x", 2));
        blocked.setStreamerName("blocked");
        Path original = Files.write(root.resolve(blocked.getStreamerName()), new byte[]{1});
        Path outside = temp.newFolder("outside").toPath();
        Files.createSymbolicLink(root.resolve(linked.getStreamerName()), outside);
        Path work = root.resolve(".highlight-tasks").resolve(staging.getJobId())
                .resolve(staging.getRecordedAt()).resolve(".highlight-work");
        Files.createSymbolicLink(Files.createDirectories(work).resolve("inputs"), outside);
        for (HighlightJob request : Arrays.asList(linked, staging, blocked)) {
            request.getVideos().get(0).setDownloadExpiresAt(1);
            assertTrue(queue.submit(request));
        }
        receive();
        assertEquals(0, queue.requests().size());
        assertTrue(files.pending().isEmpty());
        assertEquals(0, outside.toFile().list().length);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(original));
        verifyZeroInteractions(downloader);
    }

    @Test public void expiredRequestCannotReadOrWriteAnIndexThroughALink() throws Exception {
        Path outside = temp.newFolder("outside").toPath();
        Files.createSymbolicLink(temp.getRoot().toPath().resolve(".highlight-tasks"), outside);
        HighlightJob request = job();
        request.getVideos().get(0).setDownloadExpiresAt(1);
        assertTrue(queue.submit(request));
        receive();
        assertEquals(0, outside.toFile().list().length);
        assertTrue(queue.pending(request.getJobId()));
        Path marker = Files.write(outside.resolve(request.getJobId() + ".done"), new byte[]{1});
        receive();
        assertTrue(queue.pending(request.getJobId()));
        Path index = temp.getRoot().toPath().resolve(".highlight-tasks");
        Files.delete(index);
        Files.createSymbolicLink(Files.createDirectory(index).resolve(marker.getFileName()), marker);
        files.save(LocalHighlightTask.pending(request));
        assertEquals(1, files.pending().size());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(marker));
        verifyZeroInteractions(downloader);
    }

    @Test public void missingVideoLeavesNoRedisRequestOrReplyAndReplayDoesNotDownloadAgain() throws Exception {
        HighlightJob job = job();
        for (int attempt = 0; attempt < 2; attempt++) {
            assertTrue(queue.submit(job));
            receive();
            assertTrue(queue.requests().isEmpty());
            assertTrue(files.received(job.getJobId()));
            assertTrue(files.pending().isEmpty());
            for (String key : redis.getKeys().getKeysByPattern("sm:highlights:*")) {
                assertEquals("sm:highlights:delivery:ready", key);
            }
        }
        verify(downloader).download(any(), any());
    }

    @Test public void videoCannotUseAnOssAddress() {
        HighlightJob job = job();
        job.assets().get(0).setDownloadUrl("https://oss.example.test/video");
        try { queue.submit(job); fail("Invalid video route"); }
        catch (IllegalArgumentException expected) { assertTrue(queue.requests().isEmpty()); }
    }

    private HighlightTaskQueue queue() throws Exception {
        HighlightTaskQueue value = new HighlightTaskQueue();
        set(value, "highlightRedisClient", redis);
        value.init(); return value;
    }

    private HighlightJob job() {
        HighlightJob job = new HighlightJob();
        job.setJobId(String.join("", Collections.nCopies(64, "b")));
        job.setStreamerName("neutral");
        job.setRecordedAt("2026-12-11-00-00-00");
        job.setGame(HighlightGame.LOL);
        job.setReviewPolicy(HighlightReviewPolicy.forGame(HighlightGame.LOL));
        PublicationPlan publication = new PublicationPlan(); job.setPublication(publication);
        HighlightJob.Asset asset = new HighlightJob.Asset(); asset.setUposAuth("temp-token");
        asset.setFilename("P01.mp4");
        asset.setDownloadUrl("https://upos-test.bilivideo.com/P01.mp4");
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 86400000); asset.setBytes(1); asset.setSha256(job.getJobId());
        job.setVideos(Collections.singletonList(asset)); return job;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }
}
