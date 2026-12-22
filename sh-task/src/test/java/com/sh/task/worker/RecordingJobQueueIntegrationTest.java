package com.sh.task.worker;

import com.sh.task.model.RecordingTaskState;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.RecordingJobQueue;
import com.sh.common.delivery.PublicationPlan;
import com.alibaba.fastjson.JSON;
import com.sh.common.delivery.HighlightGame;
import com.sh.common.utils.FileStoreUtil;
import okhttp3.Request;
import java.net.ProtocolException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import com.sh.task.LocalRedisTest;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.mockito.Mockito.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.lang.reflect.Field;
import java.util.*;
import static com.sh.task.ReviewPolicyFixture.policy;
import static org.junit.Assert.*;

public class RecordingJobQueueIntegrationTest extends LocalRedisTest {
    @Test public void pendingJobDoesNotPreventReceivingAnotherJob() throws Exception {
        RecordingJob first = job(), second = job();
        second.setJobId(String.join("", Collections.nCopies(64, "c")));
        assertTrue(queue.submit(first));
        assertTrue(queue.submit(second));
        assertEquals(2, queue.requests().size());
        Set<String> keys = redis.keys("*");
        assertEquals(new HashSet<>(Arrays.asList("sm:highlights:delivery:ready", "sm:highlights:delivery:requests")), keys);
        queue.remove(second.getJobId());
        assertEquals(Collections.singleton(first.getJobId()), queue.requests().keySet());
    }

    @Test public void heartbeatHasATtlAndShutdownRetainsPendingWork() {
        assertTrue(queue.submit(job()));
        Long ttl = redis.getExpire("sm:highlights:delivery:ready");
        assertTrue(ttl > 0 && ttl <= 30);
        queue.unavailable();
        assertFalse(queue.accepting());
        assertTrue(queue.pending(job().getJobId()));
        RecordingJob next = job();
        next.setJobId(String.format("%064x", 1));
        assertFalse(queue.submit(next));
        assertEquals(1, queue.requests().size());
    }

    private LettuceConnectionFactory lettuce;
    private StringRedisTemplate redis;
    private RecordingJobQueue queue;
    private final RecordingTaskStorage files = new RecordingTaskStorage();
    private RecordingDownloader downloader = mock(RecordingDownloader.class);
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Before public void connect() throws Exception {
        lettuce = new LettuceConnectionFactory("127.0.0.1", port);
        lettuce.afterPropertiesSet();
        redis = new StringRedisTemplate(lettuce);
        queue = queue();
        queue.heartbeat();
    }

    @After public void cleanup() {
        if (lettuce != null) { lettuce.destroy(); }
    }

    @Test public void restartRecoversPendingAndCompletedHistoryDoesNotConsumeCapacity() throws Exception {
        queue.unavailable();
        assertFalse(queue.accepting());
        assertFalse(queue.submit(job()));
        assertTrue(queue.requests().isEmpty());
        queue.heartbeat();
        assertTrue(queue.requests().isEmpty());
        assertTrue(queue.accepting());
        RecordingJob job = job();
        assertTrue(queue.submit(job));
        job.getVideos().get(0).setUposAuth("replacement");
        assertTrue(queue.submit(job));
        RecordingJobQueue restarted = queue();
        assertEquals(Collections.singleton(job.getJobId()), restarted.requests().keySet());
        String payload = restarted.requests().get(job.getJobId());
        assertEquals("temp-token", JSON.parseObject(payload, RecordingJob.class).assets().get(0).getUposAuth());
        restarted.remove(job.getJobId());
        assertTrue(queue.requests().isEmpty());
        job = job();
        assertTrue(queue.submit(job));
        for (int i = 1; i < 8; i++) {
            RecordingJob extra = job();
            extra.setJobId(String.format("%064x", i));
            assertTrue(queue.submit(extra));
        }
        RecordingJob other = job();
        other.setJobId(String.join("", Collections.nCopies(64, "c")));
        assertFalse(queue.accepting());
        assertFalse(queue.submit(other));
        assertTrue(queue.submit(job));
    }

    private void receive() throws Exception {
        RecordingTaskScheduler scheduler = new RecordingTaskScheduler();
        set(files, "root", temp.getRoot().toPath().resolve(".highlight-tasks"));
        RecordingTaskProcessor processor = new RecordingTaskProcessor();
        set(processor, "storage", files);
        set(processor, "downloader", downloader);
        set(scheduler, "queue", queue);
        set(scheduler, "processor", processor);
        set(scheduler, "storage", files);
        Method receive = RecordingTaskScheduler.class.getDeclaredMethod("receive");
        receive.setAccessible(true);
        receive.invoke(scheduler);
    }

    @Test public void expiredRequestsReleaseCapacityEvenWhenDiskOrDirectoryBlocksIntake() throws Exception {
        Path root = temp.getRoot().toPath();
        RecordingJob large = job(), occupied = job();
        large.getVideos().get(0).setBytes(Files.getFileStore(root).getTotalSpace());
        occupied.setJobId(String.format("%064x", 1));
        occupied.setStreamerName("another");
        Path record = root.resolve(occupied.getStreamerName()).resolve(occupied.getRecordedAt());
        Path original = Files.write(Files.createDirectories(record).resolve("P01.mp4"), new byte[]{1});
        for (RecordingJob request : Arrays.asList(large, occupied)) {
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
        RecordingJob missingVideo = job(), missingSource = job(), invalidName = job();
        missingVideo.setVideos(Collections.singletonList(null));
        missingSource.getVideos().get(0).setFilename("../P01.mp4");
        invalidName.setStreamerName("../other");
        int index = 0;
        for (RecordingJob invalid : Arrays.asList(missingVideo, missingSource, invalidName)) {
            invalid.setJobId(String.format("%064x", ++index));
            redis.opsForHash().put("sm:highlights:delivery:requests", invalid.getJobId(), JSON.toJSONString(invalid));
        }
        receive();
        assertEquals(0, queue.requests().size());
        verifyZeroInteractions(downloader);
    }

    @Test public void expiredRequestsCannotStayBlockedByUnsafeRecordingOrStagingDirectories() throws Exception {
        Path root = temp.getRoot().toPath();
        RecordingJob linked = job(), staging = job(), blocked = job();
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
        for (RecordingJob request : Arrays.asList(linked, staging, blocked)) {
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
        RecordingJob request = job();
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
        files.save(RecordingTaskState.pending(request));
        assertEquals(1, files.pending().size());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(marker));
        verifyZeroInteractions(downloader);
    }

    @Test public void twoBrokenTransfersKeepTheJobAndResumeOnlyTheUnfinishedPartOnNextPoll() throws Exception {
        RecordingJob job = job();
        RecordingJob.Asset first = job.getVideos().get(0);
        RecordingJob.Asset second = job().getVideos().get(0);
        second.setFilename("P02.mp4");
        second.setDownloadUrl("https://upos-test.bilivideo.com/P02.mp4");
        byte[] video = {1, 2, 3, 4};
        String digest = FileStoreUtil.sha256(Files.write(temp.newFile().toPath(), video).toFile());
        job.setVideos(Arrays.asList(first, second));
        for (RecordingJob.Asset asset : job.getVideos()) {
            asset.setBytes(video.length);
            asset.setSha256(digest);
        }
        downloader = new RecordingDownloader();
        HttpFileDownloader http = mock(HttpFileDownloader.class);
        set(downloader, "http", http);
        List<String> downloads = new ArrayList<>();
        when(http.download(any(), any(), anyLong())).thenAnswer(call -> {
            Request request = call.getArgument(0);
            Path pending = call.getArgument(1);
            long offset = Files.exists(pending) ? Files.size(pending) : 0;
            downloads.add(request.url().encodedPath() + "@" + offset);
            if (downloads.size() == 2 || downloads.size() == 3) {
                Files.write(pending, Arrays.copyOf(video, (int) offset + 1));
                throw new ProtocolException("unexpected end of stream");
            }
            Files.write(pending, video);
            return true;
        });
        assertTrue(queue.submit(job));
        receive();
        assertTrue(queue.pending(job.getJobId()));
        assertFalse(files.received(job.getJobId()));
        assertTrue(files.pending().isEmpty());
        receive();
        assertEquals(Arrays.asList("/P01.mp4@0", "/P02.mp4@0", "/P02.mp4@1", "/P02.mp4@2"), downloads);
        assertFalse(queue.pending(job.getJobId()));
        assertEquals(1, files.pending().size());
        Path inputs = files.directory(RecordingTaskState.pending(job)).resolve(".highlight-work/inputs");
        assertArrayEquals(video, Files.readAllBytes(inputs.resolve("P02.mp4")));
    }

    @Test public void missingVideoLeavesNoRedisRequestOrReplyAndReplayDoesNotDownloadAgain() throws Exception {
        RecordingJob job = job();
        for (int attempt = 0; attempt < 2; attempt++) {
            assertTrue(queue.submit(job));
            receive();
            assertTrue(queue.requests().isEmpty());
            assertTrue(files.received(job.getJobId()));
            assertTrue(files.pending().isEmpty());
            for (String key : redis.keys("sm:highlights:*")) {
                assertEquals("sm:highlights:delivery:ready", key);
            }
        }
        verify(downloader).download(any(), any());
    }

    @Test public void videoCannotUseAnOssAddress() {
        RecordingJob job = job();
        job.assets().get(0).setDownloadUrl("https://oss.example.test/video");
        try { queue.submit(job); fail("Invalid video route"); }
        catch (IllegalArgumentException expected) { assertTrue(queue.requests().isEmpty()); }
    }

    private RecordingJobQueue queue() throws Exception {
        RecordingJobQueue value = new RecordingJobQueue();
        set(value, "redis", redis);
        return value;
    }

    private RecordingJob job() {
        RecordingJob job = new RecordingJob();
        job.setJobId(String.join("", Collections.nCopies(64, "b")));
        job.setStreamerName("neutral");
        job.setRecordedAt("2026-12-11-00-00-00");
        job.setGame(HighlightGame.LOL);
        job.setReviewPolicy(policy());
        PublicationPlan publication = new PublicationPlan(); job.setPublication(publication);
        RecordingJob.Asset asset = new RecordingJob.Asset(); asset.setUposAuth("temp-token");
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
