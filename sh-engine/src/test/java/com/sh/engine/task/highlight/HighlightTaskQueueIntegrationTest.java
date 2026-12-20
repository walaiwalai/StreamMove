package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.model.highlight.core.HighlightReviewPolicy;
import com.sh.engine.processor.plugin.highlight.LocalHighlightReviewer;
import com.sh.engine.task.ComputeTaskConfiguration;
import com.sh.engine.task.LocalRedisTest;
import com.sh.engine.service.OssUploadService;
import com.sh.message.service.MsgSendService;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.redisson.api.*;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class HighlightTaskQueueIntegrationTest extends LocalRedisTest {
    @Test public void pendingJobDoesNotPreventReceivingAnotherJob() throws Exception {
        HighlightJob first = job(), second = job();
        second.setJobId(String.join("", Collections.nCopies(64, "c")));
        second.getCandidates().get(0).getVideo().setKey("candidates/" + second.getJobId() + "/c001.mp4");
        second.setProducerId("other");
        assertTrue(queue.submit(first));
        assertTrue(queue.submit(second));
        assertEquals(2, queue.requests().size());
        queue.confirmTakeover(second);
        assertEquals(1, queue.transfers("other").size());
        assertEquals(0, queue.transfers("test").size());
        queue.requests().remove(second.getJobId());
        HighlightReceipt receipt = HighlightReceipt.pending(second).finish(HighlightReceipt.Outcome.DELIVERED, "test");
        queue.complete(receipt);
        queue.complete(receipt);
        assertEquals(1, queue.results("other").size());
        assertEquals(0, queue.results("test").size());
        assertEquals(Collections.singleton(first.getJobId()), queue.requests().readAllKeySet());
    }

    private RedissonClient redis;
    private HighlightTaskQueue queue;
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Before public void connect() throws Exception {
        RedisProperties settings = new RedisProperties();
        settings.setHost("127.0.0.1");
        settings.setPort(port);
        redis = new ComputeTaskConfiguration().computeRedissonClient(settings);
        queue = queue();
        queue.heartbeat();
    }

    @After public void cleanup() {
        if (redis != null) { redis.shutdown(); }
    }

    @Test public void restartRecoversPendingAndCompletedHistoryDoesNotConsumeCapacity() throws Exception {
        queue.unavailable();
        assertFalse(queue.isReady());
        assertTrue(queue.submit(job()));
        assertTrue(queue.requests().isEmpty());
        queue.heartbeat();
        assertTrue(queue.requests().isEmpty());
        assertTrue(queue.isReady());
        HighlightJob job = job();
        assertTrue(queue.submit(job));
        assertTrue(queue.submit(job));
        HighlightTaskQueue restarted = queue();
        assertEquals(Collections.singleton(job.getJobId()), restarted.requests().readAllKeySet());
        restarted.confirmTakeover(job);
        restarted.confirmTakeover(job);
        assertEquals(1, queue.transfers("test").size());
        String confirmation = queue.transfers("test").readAllMap().values().iterator().next();
        assertFalse(confirmation.contains("downloadUrl"));
        restarted.requests().remove(job.getJobId());
        assertTrue(queue.requests().isEmpty());
        restarted.complete(HighlightReceipt.pending(job).finish(HighlightReceipt.Outcome.NO_HIGHLIGHT, "test"));
        assertEquals(1, queue.transfers("test").size());
        job = job();
        assertTrue(queue.submit(job));
        for (int i = 1; i < 8; i++) {
            HighlightJob extra = job();
            extra.setJobId(String.format("%064x", i));
            extra.getCandidates().get(0).getVideo().setKey("candidates/" + extra.getJobId() + "/c001.mp4");
            assertTrue(queue.submit(extra));
        }
        HighlightJob other = job();
        other.setJobId(String.join("", Collections.nCopies(64, "c")));
        other.getCandidates().get(0).getVideo().setKey("candidates/" + other.getJobId() + "/c001.mp4");
        assertFalse(queue.submit(other));
        assertTrue(queue.submit(job));
        assertEquals(1, queue.results("test").size());
    }

    @Test public void driverDeletesFromTakeoverWhileEditingIsStillRunningAndRetriesIndependently() throws Exception {
        File fixture = temp.newFile("fixture.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y",
                "-f", "lavfi", "-i", "color=c=blue:s=160x90:r=10", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", "12", "-c:v", "libx264", "-c:a", "aac", fixture.toString());
        HighlightJob job = job(); HighlightJob.Asset asset = job.getCandidates().get(0).getVideo();
        asset.setBytes(fixture.length()); asset.setSha256(FileStoreUtil.sha256(fixture));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LocalHighlightReviewer reviewer = mock(
                LocalHighlightReviewer.class);
        doAnswer(call -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) { throw new IOException("test gate timed out"); }
            return Collections.emptyList();
        }).when(reviewer).review(any(), any(), any(), any());
        TaskLocalFiles files = new TaskLocalFiles();
        set(files, "root", temp.newFolder("tasks").toPath());
        HighlightTaskLifecycle lifecycle = new HighlightTaskLifecycle();
        set(lifecycle, "handler", handler(fixture, reviewer, files));
        set(lifecycle, "queue", queue);
        set(lifecycle, "localFiles", files);
        assertTrue(queue.submit(job));
        Method receive = HighlightTaskLifecycle.class.getDeclaredMethod("receive");
        receive.setAccessible(true);
        receive.invoke(lifecycle);
        assertTrue(queue.requests().isEmpty());
        assertEquals(1, files.pending().size());
        Method process = HighlightTaskLifecycle.class.getDeclaredMethod("process", boolean.class);
        process.setAccessible(true);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> fine = executor.submit(() -> process.invoke(lifecycle, false));
        try {
            if (!entered.await(5, TimeUnit.SECONDS)) {
                fine.get(1, TimeUnit.SECONDS); fail("review was not reached");
            }
            assertEquals(1, queue.transfers("test").size());
            CandidateObjectStore store = mock(CandidateObjectStore.class);
            doThrow(new IOException("temporary deletion failure")).doNothing().when(store).delete(any());
            DriverHighlightReceipts driver = new DriverHighlightReceipts();
            set(driver, "queue", queue); set(driver, "store", store); set(driver, "producerId", "test");
            set(driver, "messages", mock(MsgSendService.class));
            Method poll = DriverHighlightReceipts.class.getDeclaredMethod("poll"); poll.setAccessible(true);
            poll.invoke(driver);
            assertEquals(1, queue.transfers("test").size());
            poll.invoke(driver);
            verify(store, times(2)).delete(any());
            assertEquals(0, queue.transfers("test").size());
            assertFalse(fine.isDone());
            assertTrue(queue.requests().isEmpty());
            release.countDown();
            fine.get(5, TimeUnit.SECONDS);
            receive.invoke(lifecycle);
            assertTrue(files.pending().isEmpty());
            assertTrue(queue.requests().isEmpty());
            assertEquals(1, queue.results("test").size());
        } finally { release.countDown(); executor.shutdownNow(); lifecycle.close(); }
    }

    @Test public void expiredLinkRequestsOnlyFreshAuthorizationAndDoesNotExpireTheJob() throws Exception {
        HighlightJob job = job(); job.getCandidates().get(0).getVideo().setDownloadExpiresAt(1);
        assertTrue(queue.submit(job));
        try { queue.renewDownloads(job); fail("renewal should remain pending"); }
        catch (StreamerRecordException expected) {
            assertEquals(ErrorEnum.PROCESS_LATER, expected.getErrorEnum());
        }
        CandidateObjectStore store = mock(CandidateObjectStore.class);
        doAnswer(call -> {
            List<HighlightJob.Asset> assets = call.getArgument(0);
            for (HighlightJob.Asset asset : assets) {
                asset.setDownloadUrl("https://download.example.test/renewed");
                asset.setDownloadExpiresAt(System.currentTimeMillis() + 60000);
            }
            return null;
        }).when(store).authorize(anyList());
        DriverHighlightReceipts driver = new DriverHighlightReceipts();
        set(driver, "queue", queue); set(driver, "store", store); set(driver, "producerId", "test");
        set(driver, "messages", mock(MsgSendService.class));
        Method poll = DriverHighlightReceipts.class.getDeclaredMethod("poll"); poll.setAccessible(true);
        poll.invoke(driver);
        queue.renewDownloads(job);
        assertEquals("https://download.example.test/renewed", job.getCandidates().get(0).getVideo().getDownloadUrl());
        assertEquals(1, queue.requests().size());
        verify(store, never()).delete(any());
        verify(store, never()).upload(anyString(), any());
    }

    private HighlightJob mixedJob() {
        HighlightJob job = job();
        HighlightJob.Asset first = job.assets().get(0);
        first.setKey("upos/" + job.getJobId() + "/c001.mp4");
        first.setDownloadUrl("https://upos-test.bilivideo.com/one");
        first.setUposAuth("test-only-credential");
        HighlightJob.Candidate other = job().getCandidates().get(0);
        other.setCandidateId("c002");
        other.getVideo().setKey("upos/" + job.getJobId() + "/c002.mp4");
        other.getVideo().setFilename("c002.mp4");
        other.getVideo().setDownloadUrl("https://upos-test.bilivideo.com/two");
        other.getVideo().setUposAuth("test-only-credential");
        job.setCandidates(Arrays.asList(job.getCandidates().get(0), other));
        HighlightJob.Asset chat = job().assets().get(0);
        chat.setFilename("candidate-danmaku.json");
        chat.setKey("candidates/" + job.getJobId() + "/" + chat.getFilename());
        chat.setVersionId("chat-version");
        job.setDanmaku(chat);
        return job;
    }

    @Test public void linkedOutboxCannotBlockFallbackOrDeleteFilesOutsideIt() throws Exception {
        HighlightJob job = mixedJob();
        Path external = temp.newFolder("unrelated").toPath();
        Path unrelated = Files.write(external.resolve(job.getJobId() + "-c001.mp4"), new byte[]{2});
        Path outbox = Files.createSymbolicLink(temp.getRoot().toPath().resolve("outbox"), external);
        OssUploadService oss = mock(OssUploadService.class);
        CandidateObjectStore store = new CandidateObjectStore();
        set(store, "outbox", outbox);
        set(store, "oss", oss);
        Path work = temp.newFolder("work").toPath();
        for (HighlightJob.Candidate part : job.getCandidates()) {
            Path file = Files.write(work.resolve(part.getVideo().getFilename()), new byte[]{1});
            part.getVideo().setSha256(FileStoreUtil.sha256(file.toFile()));
        }
        when(oss.putImmutable(any(), anyString(), anyString())).thenReturn("fallback-version");
        store.retain(job, work);
        assertFalse(job.assets().stream().anyMatch(HighlightJob.Asset::viaUpos));
        store.delete(HighlightTransfer.of(job, HighlightTransfer.Kind.ACCEPTED).getAssets());
        verify(oss, times(2)).deleteAndVerify(startsWith("candidates/"), eq("fallback-version"));
        verify(oss).deleteAndVerify(job.getDanmaku().getKey(), "chat-version");
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(unrelated));
    }

    @Test public void mixedDeliveryCanRecoverOneVideoAfterOriginalDirectoryIsGone() throws Exception {
        HighlightJob job = mixedJob();
        HighlightJob.Asset first = job.assets().get(0);
        HighlightJob.Asset chat = job.getDanmaku();
        Path outbox = temp.getRoot().toPath().resolve("outbox");
        OssUploadService oss = mock(OssUploadService.class);
        CandidateObjectStore store = new CandidateObjectStore();
        set(store, "outbox", outbox);
        set(store, "oss", oss);
        Path work = temp.newFolder("work").toPath();
        for (HighlightJob.Candidate part : job.getCandidates()) {
            Path file = Files.write(work.resolve(part.getVideo().getFilename()), new byte[]{1});
            part.getVideo().setSha256(FileStoreUtil.sha256(file.toFile()));
        }
        store.retain(job, work);
        assertTrue(queue.submit(job));
        Files.delete(work.resolve("c001.mp4"));
        Files.delete(work.resolve("c002.mp4"));
        Files.delete(work);
        String before = queue.requests().get(job.getJobId());
        try { queue.refreshAsset(job, first); fail("expected retry"); }
        catch (StreamerRecordException retry) { assertEquals(ErrorEnum.PROCESS_LATER, retry.getErrorEnum()); }
        assertTrue(queue.refreshPending(job, before));
        assertFalse(queue.transfers("test").readAllMap().values().iterator().next().contains("test-only-credential"));
        String key = "candidates/" + job.getJobId() + "/c001.mp4";
        when(oss.putImmutable(any(), eq(key), eq(first.getSha256()))).thenReturn("fallback-version");
        when(oss.signDownload(eq(key), eq("fallback-version"), any())).thenReturn("https://oss.example.test/fallback");
        DriverHighlightReceipts driver = new DriverHighlightReceipts();
        set(driver, "queue", queue); set(driver, "store", store); set(driver, "producerId", "test");
        Method poll = DriverHighlightReceipts.class.getDeclaredMethod("poll");
        poll.setAccessible(true);
        poll.invoke(driver);
        assertTrue(queue.refreshPending(job, before));
        HighlightJob updated = JSON.parseObject(queue.requests().get(job.getJobId()), HighlightJob.class);
        assertEquals("fallback-version", updated.assets().get(0).getVersionId());
        assertNull(updated.assets().get(0).getUposAuth());
        assertEquals("test-only-credential", updated.assets().get(1).getUposAuth());
        assertEquals(chat, updated.getDanmaku());
        assertEquals(first.getSha256(), updated.assets().get(0).getSha256());
        verify(oss, times(1)).putImmutable(any(), anyString(), anyString());
        updated.clearDownloadAuthorization();
        assertFalse(JSON.toJSONString(updated).contains("test-only-credential"));
        queue.confirmTakeover(updated);
        queue.requests().remove(job.getJobId());
        poll.invoke(driver);
        verify(oss).deleteAndVerify(key, "fallback-version");
        verify(oss).deleteAndVerify(chat.getKey(), "chat-version");
        verify(oss, never()).deleteAndVerify(startsWith("upos/"), any());
        assertTrue(queue.transfers("test").isEmpty());
        assertEquals(0, outbox.toFile().list().length);
    }

    @Test public void renewedAuthorizationCannotChangeTheOriginalAssetIdentity() {
        HighlightJob job = job(); HighlightJob.Asset replacement = job.getCandidates().get(0).getVideo().reference();
        replacement.setSha256(String.join("", Collections.nCopies(64, "f")));
        replacement.setDownloadUrl("https://download.example.test/renewed"); replacement.setDownloadExpiresAt(Long.MAX_VALUE);
        try { job.useDownloadAuthorization(Collections.singletonList(replacement)); fail("changed hash accepted"); }
        catch (IllegalArgumentException expected) { }
    }

    private HighlightTaskHandler handler(File fixture, LocalHighlightReviewer reviewer, TaskLocalFiles files)
            throws Exception {
        HighlightTaskHandler handler = new HighlightTaskHandler();
        CandidateDownloader downloader = mock(CandidateDownloader.class);
        doAnswer(call -> {
            Path target = call.getArgument(1); Files.createDirectories(target.getParent());
            Files.copy(fixture.toPath(), target); return true;
        }).when(downloader).download(any(), any());
        set(handler, "downloader", downloader); set(handler, "queue", queue); set(handler, "reviewer", reviewer);
        set(handler, "localFiles", files);
        return handler;
    }

    private HighlightTaskQueue queue() throws Exception {
        HighlightTaskQueue value = new HighlightTaskQueue();
        set(value, "computeRedissonClient", redis);
        value.init(); return value;
    }

    private HighlightJob job() {
        HighlightJob job = new HighlightJob();
        job.setJobId(String.join("", Collections.nCopies(64, "b")));
        job.setProducerId("test"); job.setStreamerName("neutral");
        job.setRecordedAt("2026-12-11-00-00-00");
        job.setGame(HighlightGame.LOL);
        job.setReviewPolicy(HighlightReviewPolicy.forGame(HighlightGame.LOL));
        PublicationPlan publication = new PublicationPlan(); job.setPublication(publication);
        HighlightJob.Asset asset = new HighlightJob.Asset(); asset.setKey("candidates/" + job.getJobId() + "/c001.mp4");
        asset.setFilename("c001.mp4");
        asset.setDownloadUrl("https://download.example.test/c001.mp4");
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 86400000); asset.setBytes(1); asset.setSha256(job.getJobId());
        HighlightJob.Candidate candidate = new HighlightJob.Candidate(); candidate.setCandidateId("c001");
        candidate.setVideo(asset); candidate.setDuration(12); candidate.setReason("test");
        HighlightJob.SourceSlice slice = new HighlightJob.SourceSlice(); slice.setSource("P01.mp4");
        slice.setSourceBytes(1); slice.setEnd(12); candidate.setSources(Collections.singletonList(slice));
        job.setCandidates(Collections.singletonList(candidate)); return job;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }

    @Test public void failedDeletesDoNotStarveRenewalsBehindTheFirstTenMessages() throws Exception {
        for (int i = 1; i <= 10; i++) {
            HighlightJob value = job();
            value.setJobId(String.format("%064x", i));
            value.assets().get(0).setKey("candidates/" + value.getJobId() + "/c001.mp4");
            assertTrue(queue.submit(value));
            queue.confirmTakeover(value);
            queue.requests().remove(value.getJobId());
        }
        HighlightJob waiting = job();
        try { queue.renewDownloads(waiting); fail("Expected pending renewal"); }
        catch (StreamerRecordException expected) { assertEquals(ErrorEnum.PROCESS_LATER, expected.getErrorEnum()); }
        CandidateObjectStore store = mock(CandidateObjectStore.class);
        doThrow(new IOException("Unavailable")).when(store).delete(any());
        DriverHighlightReceipts driver = new DriverHighlightReceipts();
        set(driver, "queue", queue);
        set(driver, "store", store);
        set(driver, "producerId", "test");
        Method poll = DriverHighlightReceipts.class.getDeclaredMethod("poll");
        poll.setAccessible(true);
        poll.invoke(driver);
        verify(store).authorize(anyList());
        assertEquals(10, queue.transfers("test").size());
    }

    @Test public void fullResultChannelCannotPreventNewIntakeOrLoseExistingResults() throws Exception {
        HighlightJob value = job();
        for (int i = 0; i < 32; i++) {
            value.setJobId(String.format("%064x", i));
            queue.complete(HighlightReceipt.pending(value).finish(HighlightReceipt.Outcome.DELIVERED, "test"));
        }
        assertTrue(queue.submit(job()));
        try {
            queue.complete(HighlightReceipt.pending(job()).finish(HighlightReceipt.Outcome.NO_HIGHLIGHT, "test"));
            fail("Full result channel accepted");
        } catch (StreamerRecordException expected) {
            assertEquals(ErrorEnum.PROCESS_LATER, expected.getErrorEnum());
        }
        assertEquals(32, queue.results("test").size());
        assertEquals(1, queue.requests().size());
    }
}
