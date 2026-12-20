package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.config.utils.*;
import com.sh.engine.constant.*;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.processor.plugin.highlight.*;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.service.VideoMergeService;
import com.sh.engine.processor.uploader.UploadRequest;
import com.sh.engine.processor.uploader.Uploader;
import com.sh.engine.processor.uploader.UploaderFactory;
import org.apache.commons.io.FileUtils;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class HighlightTaskHandlerTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private HighlightTaskHandler handler;
    private CandidateDownloader downloader;
    private HighlightTaskQueue queue;
    private LocalHighlightReviewer reviewer;
    private HighlightHeadlineWriter headlineWriter;
    private VideoMergeService merger;
    private File fixture;
    private Path root;
    private final TaskLocalFiles files = new TaskLocalFiles();
    private HighlightJob job;

    @Before public void setup() throws Exception {
        fixture = temp.newFile("fixture.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i",
                "color=c=blue:s=160x90:r=10", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", "12", "-c:v", "libx264", "-c:a", "aac", fixture.toString());
        root = temp.newFolder("download", ".highlight-tasks").toPath();
        handler = new HighlightTaskHandler();
        downloader = mock(CandidateDownloader.class);
        queue = mock(HighlightTaskQueue.class);
        reviewer = mock(LocalHighlightReviewer.class);
        headlineWriter = mock(HighlightHeadlineWriter.class); set(handler, "headlineWriter", headlineWriter);
        merger = mock(VideoMergeService.class);
        set(handler, "downloader", downloader); set(handler, "queue", queue); set(handler, "reviewer", reviewer); set(handler, "videoMergeService", merger);
        set(files, "root", root);
        set(handler, "localFiles", files);
        set(handler, "reviewFiles", new HighlightReviewCheckpoint());
        HighlightAdvertisementMaskDetector masks = mock(HighlightAdvertisementMaskDetector.class);
        when(masks.detect(anyList(), any(), anySet())).thenReturn(HighlightMaskPlan.empty());
        set(handler, "maskDetector", masks);
        job = job();
        doAnswer(call -> {
            Path target = call.getArgument(1);
            Files.createDirectories(target.getParent());
            Files.copy(fixture.toPath(), target, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }).when(downloader).download(any(), any());
        when(reviewer.review(any(), any(), any(), any())).thenReturn(Collections.singletonList(acceptedReview()));
        when(reviewer.select(anyList(), any(), any(), any())).thenAnswer(call -> call.getArgument(0));
        when(headlineWriter.write(any(), anyList(), any())).thenAnswer(call -> new HighlightHeadlineWriter.Headline(
                "孔位怎么反了，怪不得装不进去", HighlightHeadlineWriter.Origin.GENERATED, "fixture", "signature"));
        when(merger.mergeVerticalHighlightWithCover(anyList(), any(), anyString(), any())).thenAnswer(call -> {
            File target = call.getArgument(1);
            MediaCmd.command("ffmpeg", "-v", "error", "-nostdin", "-y", "-stream_loop", "1", "-i",
                    fixture.toString(), "-t", "13", "-c", "copy", target.toString());
            return true;
        });
    }

    @Test public void uposFailureRequestsOnlyThatAssetAndNeverAcknowledgesIt() throws Exception {
        HighlightJob.Asset video = job.assets().get(0);
        video.setKey("upos/" + job.getJobId() + "/" + video.getFilename());
        video.setVersionId(null);
        video.setUposAuth("temp-token");
        video.setDownloadUrl("https://upos-test.bilivideo.com/test");
        doReturn(false).when(downloader).download(any(), any());
        doThrow(new IllegalStateException("retry")).when(queue).refreshAsset(job, video);
        try { handler.prepare(job); fail("failed video was accepted"); }
        catch (IllegalStateException retry) { assertEquals("retry", retry.getMessage()); }
        verify(queue).refreshAsset(job, video);
        verify(queue, never()).confirmTakeover(any());
        assertFalse(Files.exists(descriptor()));
    }

    @Test public void editingCannotDownloadOrAcknowledgeAnUnpreparedJob() throws Exception {
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verifyZeroInteractions(downloader, queue, reviewer, merger);
    }

    @Test public void rejectsUnsafeNamesAndOccupiedDriverRecordBeforeDownload() throws Exception {
        for (String unsafe : Arrays.asList("..", "../outside", "/outside", "a\\b", ".highlight-tasks")) {
            job.setStreamerName(unsafe);
            try { handler.prepare(job); fail("Unsafe recording path accepted"); }
            catch (IOException expected) { assertTrue(expected.getMessage().contains("directory name")); }
        }
        job.setStreamerName("主播");
        Path outside = temp.newFolder("outside").toPath();
        Files.createSymbolicLink(directory().getParent(), outside);
        try { handler.prepare(job); fail("Linked streamer directory accepted"); }
        catch (IOException expected) { assertFalse(Files.exists(outside.resolve(job.getRecordedAt()))); }
        Files.delete(directory().getParent());
        Path original = Files.write(Files.createDirectories(directory()).resolve("highlight.mp4"), new byte[]{1});
        try { handler.prepare(job); fail("Existing driver output adopted"); }
        catch (IOException expected) { assertArrayEquals(new byte[]{1}, Files.readAllBytes(original)); }
        assertFalse(Files.exists(directory().resolve("fileStatus.json")));
        verifyZeroInteractions(downloader, queue);
    }

    @Test public void occupiedRecordingDuringDownloadKeepsStagedInputsForRetry() throws Exception {
        Path original = directory().resolve("P01.mp4");
        doAnswer(call -> {
            Path target = call.getArgument(1);
            Files.createDirectories(target.getParent());
            Files.copy(fixture.toPath(), target);
            Files.createDirectories(directory());
            Files.write(original, new byte[]{1});
            return true;
        }).when(downloader).download(any(), any());
        for (int attempt = 0; attempt < 2; attempt++) {
            try { fail("Conflict consumed request: " + handler.prepare(job).getOutcome()); }
            catch (IOException expected) { assertArrayEquals(new byte[]{1}, Files.readAllBytes(original)); }
        }
        verify(queue, never()).confirmTakeover(any());
        Files.delete(original);
        Files.delete(directory());
        files.save(handler.prepare(job));
        assertTrue(Files.isRegularFile(descriptor()));
        verify(queue).confirmTakeover(job);
        verify(downloader).download(any(), any());
    }

    @Test public void rechecksStreamerDirectoryAfterDownloadBeforeMovingInputs() throws Exception {
        Path outside = temp.newFolder("other-recording").toPath();
        doAnswer(call -> {
            Path target = call.getArgument(1);
            Files.createDirectories(target.getParent());
            Files.copy(fixture.toPath(), target);
            Files.createSymbolicLink(directory().getParent(), outside);
            return true;
        }).when(downloader).download(any(), any());
        try { handler.prepare(job); fail("Staged inputs moved through a linked directory"); }
        catch (IOException expected) { assertFalse(Files.exists(outside.resolve(job.getRecordedAt()))); }
        verify(queue, never()).confirmTakeover(any());
    }

    @Test public void refusesLinkedInputDirectoryBeforeDownload() throws Exception {
        Path work = root.resolve(job.getJobId()).resolve(job.getRecordedAt()).resolve(".highlight-work");
        Path outside = temp.newFolder("other-recording").toPath();
        Files.createSymbolicLink(Files.createDirectories(work).resolve("inputs"), outside);
        try { handler.prepare(job); fail("Download followed a linked input directory"); }
        catch (IOException expected) { assertFalse(Files.exists(outside.resolve("c001.mp4"))); }
        verifyZeroInteractions(downloader, queue);
    }

    @Test public void refusesMetadataLinkedDuringDownloadBeforeSavingOrConfirming() throws Exception {
        Path staging = root.resolve(job.getJobId()).resolve(job.getRecordedAt());
        Path outside = temp.newFolder("other-recording").toPath();
        doAnswer(call -> {
            Path target = call.getArgument(1);
            Files.createDirectories(target.getParent());
            Files.copy(fixture.toPath(), target);
            Files.createSymbolicLink(staging.resolve(".record-meta"), outside);
            return true;
        }).when(downloader).download(any(), any());
        try { handler.prepare(job); fail("Linked metadata accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("linked")); }
        assertFalse(Files.exists(outside.resolve(job.getJobId() + ".json")));
        assertFalse(Files.exists(staging.resolve("fileStatus.json")));
        assertFalse(Files.exists(files.intake(job.getJobId())));
        assertFalse(Files.exists(directory()));
        verify(queue, never()).confirmTakeover(any());
    }

    @Test public void refusesAnotherRecordingsMediaAsCompletedOutput() throws Exception {
        HighlightReceipt receipt = handler.prepare(job);
        Files.createSymbolicLink(directory().resolve("highlight.mp4"), fixture.toPath());
        try { handler.handle(receipt); fail("Linked media accepted as completed output"); }
        catch (IOException expected) { assertTrue(Files.isDirectory(directory().resolve(".highlight-work"))); }
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void restoresFromReceiptAndExpiresOnlyTheOwnedRecording() throws Exception {
        job.setStreamerName("主播（测试）");
        job.setCreatorName("公开昵称");
        files.save(handler.prepare(job));
        HighlightReceipt saved = JSON.parseObject(Files.readAllBytes(files.pending().get(0)), HighlightReceipt.class);
        files.save(handler.handle(saved));
        files.sent(job.getJobId());
        Path output = directory().resolve("highlight.mp4");
        assertEquals("孔位怎么反了，怪不得装不进去", MediaCmd.title(output.toFile()));
        assertFalse(Files.exists(root.resolve(job.getJobId()).resolve(job.getRecordedAt())));
        Path sibling = Files.createDirectories(directory().resolveSibling("2026-12-11-00-01-00"));
        Path other = Files.write(sibling.resolve("highlight.mp4"), new byte[]{2});
        Path original = Files.write(directory().resolve("P01.mp4"), new byte[]{1});
        Path cover = Files.createDirectory(directory().resolve("WECHAT_VIDEO_WEB-cover"));
        Files.write(cover.resolve("highlight#1.jpg"), new byte[]{3});
        Path metadata = Files.write(descriptor().resolveSibling("original.json"), new byte[]{4});
        Path otherCover = Files.createDirectory(directory().resolve("DOU_YIN_WEB-cover"));
        Path image = Files.write(otherCover.resolve("P01#1.jpg"), new byte[]{5});
        files.cleanup(Collections.emptySet());
        assertTrue(Files.isRegularFile(output));
        Files.write(descriptor(), new byte[]{'{'});
        Method clean = TaskLocalFiles.class.getDeclaredMethod("cleanupEntry", Path.class, String.class, long.class);
        clean.setAccessible(true);
        clean.invoke(files, root.resolve(job.getJobId() + ".done"), job.getJobId(), Long.MAX_VALUE);
        assertFalse(Files.exists(output));
        assertFalse(Files.exists(descriptor()));
        assertFalse(Files.exists(descriptor().resolveSibling("edition.json")));
        assertFalse(Files.exists(descriptor().resolveSibling("review-audit.zip")));
        assertFalse(Files.exists(cover));
        assertFalse(files.received(job.getJobId()));
        assertArrayEquals(new byte[]{4}, Files.readAllBytes(metadata));
        assertArrayEquals(new byte[]{5}, Files.readAllBytes(image));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(original));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(other));
    }

    @Test public void resumesOldAcceptedReceiptWithoutRedownloading() throws Exception {
        HighlightReceipt old = handler.prepare(job);
        old.setStreamerName(null);
        Path legacy = root.resolve(job.getJobId()).resolve(job.getRecordedAt());
        Files.move(descriptor(), directory().resolve(".record-meta/input.json"));
        Files.move(directory(), legacy);
        assertEquals(HighlightReceipt.Outcome.DELIVERED, handler.handle(old).getOutcome());
        assertTrue(Files.isRegularFile(legacy.resolve("highlight.mp4")));
        verify(downloader, times(1)).download(any(), any());
    }

    @Test public void retriesOldUnconfirmedIntakeInTheStreamerDirectory() throws Exception {
        HighlightReceipt old = handler.prepare(job);
        old.setStreamerName(null);
        FileStoreUtil.saveAtomically(files.intake(job.getJobId()).toFile(), old);
        Path legacy = root.resolve(job.getJobId()).resolve(job.getRecordedAt());
        Files.move(descriptor(), directory().resolve(".record-meta/input.json"));
        Files.move(directory(), legacy);
        files.save(handler.prepare(job));
        HighlightReceipt retry = JSON.parseObject(Files.readAllBytes(files.pending().get(0)), HighlightReceipt.class);
        assertEquals(HighlightReceipt.Outcome.DELIVERED, handler.handle(retry).getOutcome());
        assertTrue(Files.isRegularFile(directory().resolve("highlight.mp4")));
        assertFalse(Files.exists(legacy));
        verify(downloader, times(1)).download(any(), any());
    }

    @Test public void conflictingRetryCannotAcknowledgeDifferentAssets() throws Exception {
        doThrow(new IllegalStateException("Redis unavailable")).when(queue).confirmTakeover(any());
        try { handler.prepare(job); fail("confirmation failure swallowed"); }
        catch (IllegalStateException expected) { assertTrue(Files.isRegularFile(descriptor())); }
        job.getCandidates().get(0).getVideo().setSha256(String.join("", Collections.nCopies(64, "f")));
        try { handler.prepare(job); fail("different assets acknowledged"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("identity conflicts")); }
        verify(queue, times(1)).confirmTakeover(any());
        verify(downloader, times(1)).download(any(), any());
    }

    @Test public void lostDirectoryAfterUncertainConfirmationCannotRestartIntake() throws Exception {
        doThrow(new IllegalStateException("Confirmation response lost")).when(queue).confirmTakeover(any());
        try {
            handler.prepare(job);
            fail("Missing confirmation accepted");
        } catch (IllegalStateException expected) {
            assertEquals("Confirmation response lost", expected.getMessage());
        }
        FileUtils.deleteDirectory(directory().getParent().toFile());
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.prepare(job).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        verify(queue, times(1)).confirmTakeover(any());
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void missingEntireBatchReportsLossFromLocalReceiptWithoutContactingRedis() throws Exception {
        HighlightReceipt task = handler.prepare(job);
        FileUtils.deleteDirectory(directory().getParent().toFile());
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.handle(task).getOutcome());
        assertFalse(Files.exists(directory()));
        verify(queue, times(1)).confirmTakeover(any());
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void lostDescriptorBeforeEditingCannotRestartIntake() throws Exception {
        assertNull(handler.prepare(job).getOutcome());
        Path descriptor = descriptor();
        Files.move(descriptor, descriptor.resolveSibling("input.pending.json"));
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.prepare(job).getOutcome());
        Files.delete(descriptor.resolveSibling("input.pending.json"));
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.prepare(job).getOutcome());
        verify(queue, times(1)).confirmTakeover(any());
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer);
    }

    @Test public void missingPendingMediaCannotBeAcknowledgedOrDownloadedAgain() throws Exception {
        doThrow(new IllegalStateException("Redis unavailable")).when(queue).confirmTakeover(any());
        try { handler.prepare(job); fail("confirmation failure swallowed"); }
        catch (IllegalStateException expected) { assertTrue(Files.isRegularFile(descriptor())); }
        Files.delete(directory().resolve(".highlight-work/inputs/c001.mp4"));
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.prepare(job).getOutcome());
        verify(queue, times(1)).confirmTakeover(any());
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer);
    }

    @Test public void confirmsOnlyAfterDurableValidatedInputAndReentryDoesNotRepeatEditing() throws Exception {
        doAnswer(call -> {
            assertTrue(Files.isRegularFile(descriptor()));
            assertTrue(CandidateDownloader.valid(job.getCandidates().get(0).getVideo(), directory().resolve(".highlight-work/inputs/c001.mp4")));
            return null;
        }).when(queue).confirmTakeover(any());
        assertNull(handler.prepare(job).getOutcome());
        assertEquals(HighlightReceipt.Outcome.DELIVERED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        assertEquals(HighlightReceipt.Outcome.DELIVERED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        InOrder order = inOrder(queue, reviewer);
        order.verify(queue).confirmTakeover(any());
        order.verify(reviewer).review(any(), any(), any(), any());
        verify(queue, times(1)).confirmTakeover(any());
        verify(downloader, times(1)).download(any(), any());
        verify(reviewer, times(1)).review(any(), any(), any(), any());
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        verify(merger, times(1)).mergeVerticalHighlightWithCover(anyList(), any(), title.capture(), any());
        assertEquals("孔位怎么反了，怪不得装不进去", title.getValue());
        assertEquals(title.getValue(), MediaCmd.title(directory().resolve("highlight.mp4").toFile()));
    }

    @Test public void failedConfirmationRetriesWithoutRedownloadAndNeverStartsEditingEarly() throws Exception {
        doThrow(new IllegalStateException("Redis unavailable")).doNothing().when(queue).confirmTakeover(any());
        try { handler.prepare(job); fail("confirmation failure swallowed"); }
        catch (IllegalStateException expected) { }
        assertTrue(Files.isRegularFile(descriptor()));
        verifyZeroInteractions(reviewer);
        assertNull(handler.prepare(job).getOutcome());
        assertEquals(HighlightReceipt.Outcome.DELIVERED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        verify(queue, times(2)).confirmTakeover(any());
    }

    @Test public void renewedAddressCannotInvalidateAcceptedInputsOrReplaceTheirHash() throws Exception {
        assertNull(handler.prepare(job).getOutcome());
        handler.handle(HighlightReceipt.pending(job));
        job.getCandidates().get(0).getVideo().setDownloadUrl("https://download.example.test/renewed?signature=private");
        job.getCandidates().get(0).getVideo().setDownloadExpiresAt(1);
        assertEquals(HighlightReceipt.Outcome.DELIVERED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        job.getCandidates().get(0).getVideo().setSha256(String.join("", Collections.nCopies(64, "f")));
        try { handler.prepare(job); fail("replacement input accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("identity conflicts")); }
    }

    @Test public void expiredBrokenDescriptorCannotBlockTheFollowingTasks() throws Exception {
        HighlightReceipt receipt = handler.prepare(job);
        Path descriptor = descriptor();
        Files.write(descriptor, new byte[]{'{'});
        Files.write(directory().resolve("highlight.mp4"), new byte[]{1});
        Files.setLastModifiedTime(descriptor, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)));
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.handle(receipt).getOutcome());
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void expiredAcceptedTaskDoesNotReadCorruptProcessingProgress() throws Exception {
        Path descriptor = descriptor();
        FileStoreUtil.saveAtomically(descriptor.toFile(), job);
        Files.setLastModifiedTime(descriptor, FileTime.fromMillis(
                System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25)));
        Files.write(directory().resolve("fileStatus.json"), "{broken".getBytes(StandardCharsets.UTF_8));
        assertEquals(HighlightReceipt.Outcome.EXPIRED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verifyZeroInteractions(downloader, queue, reviewer, merger);
    }

    @Test public void lostInputAfterTakeoverTerminatesWithoutDownloadOrRebuild() throws Exception {
        doThrow(new IOException("review service failed")).when(reviewer).review(any(), any(), any(), any());
        assertNull(handler.prepare(job).getOutcome());
        try { handler.handle(HighlightReceipt.pending(job)); fail("review failure swallowed"); } catch (IOException expected) { }
        Files.delete(directory().resolve(".highlight-work/inputs/c001.mp4"));
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        verify(reviewer, times(1)).review(any(), any(), any(), any());
    }

    @Test public void failedDownloadDoesNotDeleteOrFinishPlugin() throws Exception {
        doThrow(new IOException("download interrupted")).when(downloader).download(any(), any());
        try { handler.prepare(job); fail("download failure swallowed"); } catch (IOException expected) { }
        verify(queue, never()).confirmTakeover(any());
        assertFalse(Files.exists(descriptor()));
    }

    @Test public void temporaryHeadlineFailureRetainsAcceptedInputs() throws Exception {
        when(headlineWriter.write(any(), anyList(), any())).thenReturn(
                new HighlightHeadlineWriter.Headline(null, HighlightHeadlineWriter.Origin.MODEL_UNAVAILABLE, "fixture", "signature"),
                new HighlightHeadlineWriter.Headline("孔位怎么反了，怪不得装不进去", HighlightHeadlineWriter.Origin.GENERATED, "fixture", "signature"));
        assertNull(handler.prepare(job).getOutcome());
        try { handler.handle(HighlightReceipt.pending(job)); fail("Rejected wording committed as a deliverable"); }
        catch (StreamerRecordException expected) { assertTrue(expected.getMessage().contains("headline")); }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(FileStatusModel.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
        assertTrue(CandidateDownloader.valid(job.getCandidates().get(0).getVideo(), directory().resolve(".highlight-work/inputs/c001.mp4")));
        verifyZeroInteractions(merger);
        assertEquals(HighlightReceipt.Outcome.DELIVERED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any()); verify(merger, times(1)).mergeVerticalHighlightWithCover(anyList(), any(), anyString(), any());
    }

    @Test public void failedEncodingDoesNotCommitPartialOutput() throws Exception {
        doAnswer(call -> {
            Files.write(((File)call.getArgument(1)).toPath(), new byte[]{1}); return false;
        }).when(merger).mergeVerticalHighlightWithCover(anyList(), any(), anyString(), any());
        assertNull(handler.prepare(job).getOutcome());
        try { handler.handle(HighlightReceipt.pending(job)); fail("encoding failure swallowed"); }
        catch (StreamerRecordException expected) { }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(FileStatusModel.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
    }

    @Test public void missingCompletedOutputCannotBeRebuilt() throws Exception {
        assertNull(handler.prepare(job).getOutcome());
        handler.handle(HighlightReceipt.pending(job));
        Files.delete(directory().resolve("highlight.mp4"));
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verify(reviewer, times(1)).review(any(), any(), any(), any());
    }

    @Test public void publicationRetrySkipsSuccessfulTargetsAndDoesNotRepeatDownloadOrEditing() throws Exception {
        job.getPublication().setPlatforms(Arrays.asList("WECHAT_VIDEO_WEB", "DOU_YIN_WEB"));
        Uploader first = mock(Uploader.class);
        Uploader second = mock(Uploader.class);
        when(first.upload(any())).thenReturn(true);
        when(second.upload(any())).thenReturn(false, true);
        Field uploaders = UploaderFactory.class.getDeclaredField("uploaderMap");
        Field semaphores = UploaderFactory.class.getDeclaredField("uploaderSemaphoreMap");
        uploaders.setAccessible(true); semaphores.setAccessible(true);
        Object previousUploaders = uploaders.get(null), previousSemaphores = semaphores.get(null);
        Map<String, Uploader> targets = new HashMap<>();
        targets.put("WECHAT_VIDEO_WEB", first); targets.put("DOU_YIN_WEB", second);
        Map<String, Semaphore> permits = new HashMap<>();
        permits.put("WECHAT_VIDEO_WEB", new Semaphore(1));
        permits.put("DOU_YIN_WEB", new Semaphore(1));
        try {
            uploaders.set(null, targets); semaphores.set(null, permits);
            assertNull(handler.prepare(job).getOutcome());
            try { handler.handle(HighlightReceipt.pending(job)); fail("publication failure swallowed"); }
            catch (StreamerRecordException expected) { }
            assertTrue(FileStatusModel.loadFromFile(directory().toString()).isFinishPost("WECHAT_VIDEO_WEB"));
            String title = MediaCmd.title(directory().resolve("highlight.mp4").toFile());
            assertFalse(Files.exists(directory().resolve(".highlight-work")));
            assertEquals(HighlightReceipt.Outcome.PUBLISHED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
            ArgumentCaptor<UploadRequest> firstRequest = ArgumentCaptor.forClass(UploadRequest.class);
            ArgumentCaptor<UploadRequest> secondRequests = ArgumentCaptor.forClass(UploadRequest.class);
            verify(first, times(1)).upload(firstRequest.capture()); verify(second, times(2)).upload(secondRequests.capture());
            assertEquals(directory().toString(), firstRequest.getValue().getRecordPath());
            assertEquals(directory().resolve("highlight.mp4").toFile(), firstRequest.getValue().singleVideo());
            assertEquals(title, firstRequest.getValue().getMetadata().getTitle());
            for (UploadRequest request : secondRequests.getAllValues()) { assertEquals(title, request.getMetadata().getTitle()); }
            verify(downloader, times(1)).download(any(), any());
            verify(reviewer, times(1)).review(any(), any(), any(), any());
            verify(headlineWriter, times(1)).write(any(), anyList(), any());
        } finally { uploaders.set(null, previousUploaders); semaphores.set(null, previousSemaphores); }
    }

    private HighlightClipReview acceptedReview() throws Exception {
        HighlightEvidence.Event event = RemoteHighlightRules.event("assembly", "self", "part", 6, 5);
        HighlightEvidence evidence = new HighlightEvidence(Collections.singletonList(event), Collections.emptyList());
        evidence.attachMedia(12, fixture.getName(), Collections.emptyList(), Collections.emptyList());
        Map<String, HighlightClipReview.ImageEvidence> index = new LinkedHashMap<>();
        for (int time : new int[]{0, 6, 11}) { index.put("f" + time, new HighlightClipReview.ImageEvidence(time, "unused", "digest")); }
        HighlightClipReview.Decision decision = JSON.parseObject(
                "{\"keep\":true,\"outcome\":\"highlight\",\"score\":9,\"actor\":\"self\",\"kind\":\"MECHANICAL_OUTPLAY\",\"reason\":\"visible operation\","
                + "\"startEvidenceId\":\"f0\",\"coreEvidenceId\":\"f6\",\"endEvidenceId\":\"f11\",\"evidenceIds\":[\"f0\",\"f6\",\"f11\"],"
                + "\"lifeStates\":[{\"evidenceId\":\"f6\",\"state\":\"unknown\"},{\"evidenceId\":\"f11\",\"state\":\"unknown\"}]}", HighlightClipReview.Decision.class);
        HighlightClipReview.Action action = new HighlightClipReview.Action();
        action.setType(HighlightClipReview.ActionType.POSITIONING); action.setDescription("Visible assembly action");
        action.setEvidenceIds(decision.getEvidenceIds()); decision.setAction(action);
        return new HighlightClipReview(fixture, decision, evidence, index, "action-001");
    }

    private HighlightJob job() throws Exception {
        HighlightJob value = new HighlightJob();
        value.setJobId(String.join("", Collections.nCopies(64, "a")));
        value.setProducerId("test"); value.setStreamerName("neutral");
        value.setRecordedAt("2026-12-11-00-00-00"); value.setGame(HighlightGame.LOL);
        value.setReviewPolicy(HighlightReviewPolicy.forGame(HighlightGame.LOL));
        PublicationPlan publication = new PublicationPlan();
        value.setPublication(publication);
        HighlightJob.Asset asset = new HighlightJob.Asset();
        asset.setKey("candidates/" + value.getJobId() + "/c001.mp4"); asset.setFilename("c001.mp4");
        asset.setDownloadUrl("https://download.example.test/c001.mp4");
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 86400000);
        asset.setBytes(fixture.length()); asset.setSha256(FileStoreUtil.sha256(fixture));
        HighlightJob.SourceSlice slice = new HighlightJob.SourceSlice(); slice.setSource("P01.mp4");
        slice.setSourceBytes(fixture.length()); slice.setStart(0); slice.setEnd(12);
        HighlightJob.Candidate candidate = new HighlightJob.Candidate(); candidate.setCandidateId("c001");
        candidate.setReason("test"); candidate.setVideo(asset); candidate.setDuration(12);
        candidate.setSources(Collections.singletonList(slice)); value.setCandidates(Collections.singletonList(candidate));
        return value;
    }

    private Path descriptor() { return directory().resolve(".record-meta").resolve(job.getJobId() + ".json"); }
    private Path directory() { return root.getParent().resolve(job.getStreamerName()).resolve(job.getRecordedAt()); }
    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }

    @Test public void shortPlayableRenderDoesNotMatchTheEditPlan() throws Exception {
        doAnswer(call -> {
            File video = call.getArgument(1);
            MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", fixture.toString(),
                    "-t", "1", "-c", "copy", video.toString());
            return true;
        }).when(merger).mergeVerticalHighlightWithCover(anyList(), any(), anyString(), any());
        handler.prepare(job);
        try { handler.handle(HighlightReceipt.pending(job)); fail("Truncated deliverable accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("duration")); }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(FileStatusModel.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
    }

    @Test public void unsupportedDestinationIsRejectedBeforeDownload() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("ALI_DRIVER"));
        try { handler.prepare(job); fail("Unregistered uploader accepted"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("destination")); }
        verifyZeroInteractions(downloader);
    }

    @Test public void rejectedDraftTerminatesWithoutPublishingOrFallingBack() throws Exception {
        when(headlineWriter.write(any(), anyList(), any())).thenReturn(
                new HighlightHeadlineWriter.Headline(null, HighlightHeadlineWriter.Origin.DRAFT_REJECTED, "fixture", "signature"));
        handler.prepare(job);
        assertEquals(HighlightReceipt.Outcome.HEADLINE_REJECTED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        verifyZeroInteractions(merger);
    }

    @Test public void firstPlatformFailureDoesNotDelayOthersOrExpireFromIntakeTime() throws Exception {
        job.getPublication().setPlatforms(Arrays.asList("WECHAT_VIDEO_WEB", "DOU_YIN_WEB"));
        job.getPublication().setFailedUploadHours(48);
        Uploader first = mock(Uploader.class);
        Uploader second = mock(Uploader.class);
        when(first.upload(any())).thenThrow(new IOException("unavailable")).thenReturn(true);
        when(second.upload(any())).thenReturn(true);
        Field uploaders = UploaderFactory.class.getDeclaredField("uploaderMap");
        Field semaphores = UploaderFactory.class.getDeclaredField("uploaderSemaphoreMap");
        uploaders.setAccessible(true);
        semaphores.setAccessible(true);
        Object oldUploaders = uploaders.get(null);
        Object oldPermits = semaphores.get(null);
        Map<String, Uploader> targets = new HashMap<>();
        targets.put("WECHAT_VIDEO_WEB", first);
        targets.put("DOU_YIN_WEB", second);
        Map<String, Semaphore> permits = new HashMap<>();
        targets.keySet().forEach(name -> permits.put(name, new Semaphore(1)));
        try {
            uploaders.set(null, targets);
            semaphores.set(null, permits);
            handler.prepare(job);
            try { handler.handle(HighlightReceipt.pending(job)); fail("Partial failure must remain pending"); }
            catch (StreamerRecordException expected) { assertTrue(expected.getMessage().contains("incomplete")); }
            verify(second).upload(any());
            Files.setLastModifiedTime(descriptor(),
                    FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(49)));
            assertEquals(HighlightReceipt.Outcome.PUBLISHED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
            // 末个平台成功落盘后，若终态回执写入中断，重启仍应报告已发布。
            assertEquals(HighlightReceipt.Outcome.PUBLISHED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
            verify(first, times(2)).upload(any());
            verify(second).upload(any());
            verify(downloader).download(any(), any());
            verify(reviewer).review(any(), any(), any(), any());
        } finally {
            uploaders.set(null, oldUploaders);
            semaphores.set(null, oldPermits);
        }
    }

    @Test public void missingPublicationProgressCannotResetAlreadyDeliveredPlatforms() throws Exception {
        handler.prepare(job);
        handler.handle(HighlightReceipt.pending(job));
        Files.delete(directory().resolve("fileStatus.json"));
        assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        assertFalse(Files.exists(directory().resolve("fileStatus.json")));
    }

    @Test public void brokenProgressCannotKeepCompletedMediaPendingForever() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("WECHAT_VIDEO_WEB"));
        handler.prepare(job);
        Files.write(directory().resolve("highlight.mp4"), new byte[]{1});
        Files.setLastModifiedTime(descriptor(),
                FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)));
        Path progress = directory().resolve("fileStatus.json");
        for (String invalid : Arrays.asList("{", "{\"finishedPlatforms\":null}")) {
            byte[] bytes = invalid.getBytes(StandardCharsets.UTF_8);
            Files.write(progress, bytes);
            assertEquals(HighlightReceipt.Outcome.INPUT_LOST, handler.handle(HighlightReceipt.pending(job)).getOutcome());
            assertArrayEquals(bytes, Files.readAllBytes(progress));
        }
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void expiredFailedPublicationUsesTheSnapshotAndFirstFailure() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("WECHAT_VIDEO_WEB"));
        job.getPublication().setFailedUploadHours(30);
        handler.prepare(job);
        FileStatusModel status = FileStatusModel.loadFromFile(directory().toString());
        status.failPost("WECHAT_VIDEO_WEB", System.currentTimeMillis() - TimeUnit.HOURS.toMillis(31));
        status.failPost("WECHAT_VIDEO_WEB");
        status.writeSelfToFile(directory().toString());
        assertEquals(HighlightReceipt.Outcome.EXPIRED, handler.handle(HighlightReceipt.pending(job)).getOutcome());
        verifyZeroInteractions(reviewer, merger);
    }
}
