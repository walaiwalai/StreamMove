package com.sh.task.worker;

import com.sh.task.model.RecordingTaskState;
import com.sh.common.delivery.HighlightGame;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.PublicationPlan;
import com.sh.task.model.HighlightMaskPlan;
import com.sh.task.highlight.HighlightProcessor;
import com.sh.task.highlight.HighlightCoverSelector;
import com.sh.task.highlight.CandidateMediaCutter;
import com.sh.task.highlight.CandidateRecallPlanner;
import com.sh.task.highlight.HighlightAdvertisementMaskDetector;
import com.sh.task.highlight.HighlightHeadlineWriter;
import com.sh.task.highlight.HighlightReviewCheckpoint;
import com.sh.task.highlight.HighlightTimelineScanner;
import com.sh.task.highlight.HighlightReviewer;
import com.sh.task.highlight.GameHighlightRules;
import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightEvidence;
import com.sh.task.model.HighlightProcessContext;
import com.alibaba.fastjson.JSON;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.utils.*;
import com.sh.task.highlight.analysis.SeiMediaClock;
import com.sh.common.media.MediaCmd;
import com.sh.common.media.VideoDurationDetectCmd;
import com.sh.task.highlight.HighlightVideoRenderer;
import com.sh.common.uploader.UploadRequest;
import com.sh.common.uploader.Uploader;
import com.sh.common.uploader.PublicationService;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.apache.commons.io.FileUtils;
import org.mockito.ArgumentCaptor;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static com.sh.task.ReviewPolicyFixture.policy;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class RecordingTaskProcessorTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private RecordingTaskProcessor processor;
    private final HighlightProcessor highlights = new HighlightProcessor();
    private final PublicationService publicationService = new PublicationService();
    private RecordingDownloader downloader;
    private HighlightReviewer reviewer;
    private HighlightHeadlineWriter headlineWriter;
    private HighlightVideoRenderer merger;
    private final HighlightCoverSelector coverSelector = mock(HighlightCoverSelector.class);
    private File fixture;
    private Path root;
    private final RecordingTaskStorage files = new RecordingTaskStorage();
    private RecordingJob job;
    private final CandidateRecallPlanner planner = mock(CandidateRecallPlanner.class);
    private final HighlightTimelineScanner timeline = mock(HighlightTimelineScanner.class);

    @Before public void setup() throws Exception {
        fixture = temp.newFile("fixture.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i",
                "color=c=blue:s=160x90:r=10", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", "12", "-c:v", "libx264", "-c:a", "aac", fixture.toString());
        root = temp.newFolder("download", ".highlight-tasks").toPath();
        processor = new RecordingTaskProcessor();
        downloader = mock(RecordingDownloader.class);
        reviewer = mock(HighlightReviewer.class);
        headlineWriter = mock(HighlightHeadlineWriter.class); set(highlights, "headlineWriter", headlineWriter);
        set(highlights, "coverSelector", coverSelector);
        merger = mock(HighlightVideoRenderer.class);
        set(processor, "downloader", downloader); set(highlights, "reviewer", reviewer); set(highlights, "renderer", merger);
        set(files, "root", root);
        set(processor, "storage", files);
        set(processor, "highlights", highlights);
        set(processor, "publicationService", publicationService);
        set(highlights, "clock", new SeiMediaClock());
        set(highlights, "timeline", timeline);
        set(highlights, "planner", planner);
        set(highlights, "cutter", new CandidateMediaCutter());
        when(planner.recall(any(), anyList(), anyList(), any(), any())).thenReturn(
                Collections.singletonList(new CandidateRecallPlanner.Window(0, 12, 1, "fixture")));
        set(highlights, "reviewFiles", new HighlightReviewCheckpoint());
        HighlightAdvertisementMaskDetector masks = mock(HighlightAdvertisementMaskDetector.class);
        when(masks.detect(anyList(), any(), anySet())).thenReturn(HighlightMaskPlan.empty());
        set(highlights, "maskDetector", masks);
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
        when(merger.mergeWithCover(anyList(), any(), any(), any(), eq(HighlightGame.LOL))).thenAnswer(call -> {
            File target = call.getArgument(1);
            MediaCmd.command("ffmpeg", "-v", "error", "-nostdin", "-y", "-stream_loop", "1", "-i",
                    fixture.toString(), "-t", "13", "-c", "copy", target.toString());
            return true;
        });
    }

    @Test public void localDanmakuUsesDownloadedChatWithoutReplacingSourceOrPublishing() throws Exception {
        job.setStreamerName("O'Brien: 直播[测试], 01");
        set(processor, "danmakuRenderer", new DanmakuRenderer());
        job.setGame(null);
        job.setReviewPolicy(null);
        job.getDanmakuTracks().put("P01.mp4", new RecordingProgress.VideoMetaInfo(12, 160, 90, 1000, 1012));
        Path chat = Files.write(temp.newFile("damaku.txt").toPath(),
                Arrays.asList("1__SEP__1001__SEP__hello__SEP__ffffff", "12__SEP__1012__SEP__next__SEP__ffffff"));
        RecordingJob.Asset asset = new RecordingJob.Asset();
        asset.setFilename(RecordingJob.DANMAKU_FILE);
        asset.setBytes(Files.size(chat));
        asset.setSha256(FileStoreUtil.sha256(chat.toFile()));
        asset.setDownloadUrl("https://oss.example.test/chat");
        asset.setDownloadExpiresAt(Long.MAX_VALUE);
        job.setDanmaku(asset);
        doAnswer(call -> {
            Files.copy(chat, (Path) call.getArgument(1));
            return true;
        }).when(downloader).download(eq(asset), any());
        RecordingTaskState task = processor.prepare(job);
        assertEquals(RecordingTaskState.Outcome.DELIVERED, processor.process(task).getOutcome());
        Path inputs = directory().resolve(".highlight-work/inputs");
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), inputs.resolve("P01.mp4")));
        String subtitles = new String(Files.readAllBytes(inputs.resolve("P01.mp4.ass")), StandardCharsets.UTF_8);
        assertTrue(subtitles.contains("hello"));
        assertFalse(subtitles.contains("next"));
        Path rendered = directory().resolve("danmaku/带弹幕-P01.mp4");
        VideoDurationDetectCmd duration = new VideoDurationDetectCmd(rendered.toFile().getAbsolutePath());
        duration.execute(10);
        assertEquals(12, duration.getDurationSeconds(), .25);
        assertTrue(RecordingProgress.loadFromFile(directory().toString()).isFinishedPlugin("DAMAKU_MERGE"));
        verifyZeroInteractions(timeline, reviewer, merger);
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
    }

    @Test public void scansDownloadedOriginalLocallyAndStopsWhenNoCandidatesAreFound() throws Exception {
        when(planner.recall(any(), anyList(), anyList(), any(), any())).thenReturn(Collections.emptyList());
        RecordingTaskState task = processor.prepare(job);
        verifyZeroInteractions(timeline);
        assertEquals(RecordingTaskState.Outcome.NO_HIGHLIGHT, processor.process(task).getOutcome());
        ArgumentCaptor<HighlightProcessContext> input = ArgumentCaptor.forClass(HighlightProcessContext.class);
        verify(timeline).scan(input.capture(), eq(HighlightGame.LOL), anyList());
        assertEquals(directory().resolve(".highlight-work/inputs/P01.mp4").toFile(), input.getValue().getSourceVideos().get(0));
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void unavailableUposVideoEndsThisBatchWithoutEditing() throws Exception {
        doReturn(false).when(downloader).download(any(), any());
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.prepare(job).getOutcome());
        assertFalse(Files.exists(descriptor()));
        verifyZeroInteractions(reviewer, merger);
    }


    @Test public void editingCannotDownloadAnUnpreparedJob() throws Exception {
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verifyZeroInteractions(downloader, reviewer, merger);
    }

    @Test public void rejectsUnsafeNamesAndOccupiedDriverRecordBeforeDownload() throws Exception {
        for (String unsafe : Arrays.asList("..", "../outside", "/outside", "a\\b", ".highlight-tasks")) {
            job.setStreamerName(unsafe);
            try { processor.prepare(job); fail("Unsafe recording path accepted"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("directory name")); }
        }
        job.setStreamerName("主播");
        Path outside = temp.newFolder("outside").toPath();
        Files.createSymbolicLink(directory().getParent(), outside);
        try { processor.prepare(job); fail("Linked streamer directory accepted"); }
        catch (IOException expected) { assertFalse(Files.exists(outside.resolve(job.getRecordedAt()))); }
        Files.delete(directory().getParent());
        Path original = Files.write(Files.createDirectories(directory()).resolve("highlight.mp4"), new byte[]{1});
        try { processor.prepare(job); fail("Existing driver output adopted"); }
        catch (IOException expected) { assertArrayEquals(new byte[]{1}, Files.readAllBytes(original)); }
        assertFalse(Files.exists(directory().resolve("fileStatus.json")));
        verifyZeroInteractions(downloader);
    }

    @Test public void completePartialFileRemainsUsableAfterAuthorizationExpires() throws Exception {
        job.getVideos().get(0).setDownloadExpiresAt(1);
        Path work = root.resolve(job.getJobId()).resolve(job.getRecordedAt()).resolve(".highlight-work/inputs");
        Files.copy(fixture.toPath(), Files.createDirectories(work).resolve("P01.mp4.part"));
        set(processor, "downloader", new RecordingDownloader());
        assertNull(processor.prepare(job).getOutcome());
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), directory().resolve(".highlight-work/inputs/P01.mp4")));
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
            try { fail("Conflict consumed request: " + processor.prepare(job).getOutcome()); }
            catch (IOException expected) { assertArrayEquals(new byte[]{1}, Files.readAllBytes(original)); }
        }
        Files.delete(original);
        Files.delete(directory());
        files.save(processor.prepare(job));
        assertTrue(Files.isRegularFile(descriptor()));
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
        try { processor.prepare(job); fail("Staged inputs moved through a linked directory"); }
        catch (IOException expected) { assertFalse(Files.exists(outside.resolve(job.getRecordedAt()))); }
    }

    @Test public void refusesLinkedInputDirectoryBeforeDownload() throws Exception {
        Path work = root.resolve(job.getJobId()).resolve(job.getRecordedAt()).resolve(".highlight-work");
        Path outside = temp.newFolder("other-recording").toPath();
        Files.createSymbolicLink(Files.createDirectories(work).resolve("inputs"), outside);
        try { processor.prepare(job); fail("Download followed a linked input directory"); }
        catch (IOException expected) { assertFalse(Files.exists(outside.resolve("P01.mp4"))); }
        verifyZeroInteractions(downloader);
    }

    @Test public void refusesMetadataLinkedDuringDownloadBeforeSaving() throws Exception {
        Path staging = root.resolve(job.getJobId()).resolve(job.getRecordedAt());
        Path outside = temp.newFolder("other-recording").toPath();
        doAnswer(call -> {
            Path target = call.getArgument(1);
            Files.createDirectories(target.getParent());
            Files.copy(fixture.toPath(), target);
            Files.createSymbolicLink(staging.resolve(".record-meta"), outside);
            return true;
        }).when(downloader).download(any(), any());
        try { processor.prepare(job); fail("Linked metadata accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("linked")); }
        assertFalse(Files.exists(outside.resolve(job.getJobId() + ".json")));
        assertFalse(Files.exists(staging.resolve("fileStatus.json")));
        assertFalse(Files.exists(directory()));
    }

    @Test public void refusesAnotherRecordingsMediaAsCompletedOutput() throws Exception {
        RecordingTaskState task = processor.prepare(job);
        Files.createSymbolicLink(directory().resolve("highlight.mp4"), fixture.toPath());
        try { processor.process(task); fail("Linked media accepted as completed output"); }
        catch (IOException expected) { assertTrue(Files.isDirectory(directory().resolve(".highlight-work"))); }
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void restoresFromIndexAndExpiresOnlyTheOwnedRecording() throws Exception {
        job.setStreamerName("主播（测试）");
        job.setCreatorName("公开昵称");
        files.save(processor.prepare(job));
        RecordingTaskState saved = JSON.parseObject(Files.readAllBytes(files.pending().get(0)), RecordingTaskState.class);
        files.save(processor.process(saved));
        Path output = directory().resolve("highlight.mp4");
        assertEquals("孔位怎么反了，怪不得装不进去", HighlightVideoRenderer.title(output.toFile()));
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
        Method clean = RecordingTaskStorage.class.getDeclaredMethod("cleanupEntry", Path.class, String.class, long.class);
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

    @Test public void conflictingRetryRejectsDifferentAssets() throws Exception {
        processor.prepare(job);
        job.getVideos().get(0).setSha256(String.join("", Collections.nCopies(64, "f")));
        try { processor.prepare(job); fail("different assets accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("identity conflicts")); }
        verify(downloader, times(1)).download(any(), any());
    }

    @Test public void missingEntireBatchReportsLossFromLocalIndexWithoutContactingRedis() throws Exception {
        RecordingTaskState task = processor.prepare(job);
        FileUtils.deleteDirectory(directory().getParent().toFile());
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(task).getOutcome());
        assertFalse(Files.exists(directory()));
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void lostDescriptorBeforeEditingCannotRestartIntake() throws Exception {
        RecordingTaskState pending = processor.prepare(job);
        Files.delete(descriptor());
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(pending).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer);
    }

    @Test public void missingPendingMediaCannotBeDownloadedAgain() throws Exception {
        processor.prepare(job);
        Files.delete(directory().resolve(".highlight-work/inputs/P01.mp4"));
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.prepare(job).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer);
    }

    @Test public void durableInputAndReentryDoNotRepeatEditing() throws Exception {
        assertNull(processor.prepare(job).getOutcome());
        assertTrue(Files.isRegularFile(descriptor()));
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), directory().resolve(".highlight-work/inputs/P01.mp4")));
        assertFalse(new String(Files.readAllBytes(descriptor())).contains("temp-token"));
        assertEquals(RecordingTaskState.Outcome.DELIVERED, processor.process(RecordingTaskState.pending(job)).getOutcome());
        assertEquals(RecordingTaskState.Outcome.DELIVERED, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        verify(reviewer, times(1)).review(any(), any(), any(), argThat(context -> "neutral".equals(context.getCreator())));
        assertTrue(RecordingProgress.loadFromFile(directory().toString()).isFinishedPlugin("LOL_HL_VOD_CUT_V2"));
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        verify(coverSelector).select(any(), any(), title.capture(), any(), any());
        verify(merger, times(1)).mergeWithCover(anyList(), any(), any(), any(), eq(HighlightGame.LOL));
        assertEquals("孔位怎么反了，怪不得装不进去", title.getValue());
        assertEquals(title.getValue(), HighlightVideoRenderer.title(directory().resolve("highlight.mp4").toFile()));
    }

    @Test public void expiredAddressCannotInvalidateAcceptedInputsOrReplaceTheirHash() throws Exception {
        assertNull(processor.prepare(job).getOutcome());
        processor.process(RecordingTaskState.pending(job));
        job.getVideos().get(0).setDownloadUrl("https://upos-test.bilivideo.com/renewed?signature=private");
        job.getVideos().get(0).setDownloadExpiresAt(1);
        assertEquals(RecordingTaskState.Outcome.DELIVERED, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        job.getVideos().get(0).setSha256(String.join("", Collections.nCopies(64, "f")));
        try { processor.prepare(job); fail("replacement input accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("identity conflicts")); }
    }

    @Test public void expiredBrokenDescriptorCannotBlockTheFollowingTasks() throws Exception {
        RecordingTaskState task = processor.prepare(job);
        Path descriptor = descriptor();
        Files.write(descriptor, new byte[]{'{'});
        Files.write(directory().resolve("highlight.mp4"), new byte[]{1});
        Files.setLastModifiedTime(descriptor, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)));
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(task).getOutcome());
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void expiredAcceptedTaskDoesNotReadCorruptProcessingProgress() throws Exception {
        Path descriptor = descriptor();
        FileStoreUtil.saveAtomically(descriptor.toFile(), job);
        Files.setLastModifiedTime(descriptor, FileTime.fromMillis(
                System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25)));
        Files.write(directory().resolve("fileStatus.json"), "{broken".getBytes(StandardCharsets.UTF_8));
        RecordingTaskState result = processor.process(RecordingTaskState.pending(job));
        assertEquals(RecordingTaskState.Outcome.EXPIRED, result.getOutcome());
        assertEquals("Local recording retention expired", result.getReason());
        verifyZeroInteractions(downloader, reviewer, merger);
    }

    @Test public void lostInputAfterDownloadTerminatesWithoutDownloadOrRebuild() throws Exception {
        doThrow(new IOException("review service failed")).when(reviewer).review(any(), any(), any(), any());
        assertNull(processor.prepare(job).getOutcome());
        try { processor.process(RecordingTaskState.pending(job)); fail("review failure swallowed"); } catch (IOException expected) { }
        Files.delete(directory().resolve(".highlight-work/inputs/P01.mp4"));
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any());
        verify(reviewer, times(1)).review(any(), any(), any(), any());
    }

    @Test public void failedDownloadDoesNotDeleteOrFinishPlugin() throws Exception {
        doAnswer(call -> {
            assertEquals(job.getJobId(), MDC.get(HttpFileDownloader.TASK_ID));
            assertEquals(job.getStreamerName(), MDC.get(HttpFileDownloader.STREAMER));
            throw new IOException("download interrupted");
        }).when(downloader).download(any(), any());
        try { processor.prepare(job); fail("download failure swallowed"); } catch (IOException expected) { }
        assertNull(MDC.get(HttpFileDownloader.TASK_ID));
        assertNull(MDC.get(HttpFileDownloader.STREAMER));
        assertFalse(Files.exists(descriptor()));
    }

    @Test public void intakeLogsOnlyVerifiedInputsWithoutCredentials() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(RecordingTaskProcessor.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertNull(processor.prepare(job).getOutcome());
            assertNull(MDC.get(HttpFileDownloader.TASK_ID));
            assertNull(MDC.get(HttpFileDownloader.STREAMER));
            List<String> messages = new ArrayList<>();
            for (ILoggingEvent event : logs.list) {
                String message = event.getFormattedMessage();
                assertFalse(message.contains("temp-token"));
                assertFalse(message.contains("https://"));
                if (message.contains(job.getJobId()) && message.contains(job.getStreamerName())) { messages.add(message); }
            }
            assertTrue(messages.stream().anyMatch(line -> line.contains("Recording intake started") && line.contains("LOL")));
            assertTrue(messages.stream().anyMatch(line -> line.contains("P01.mp4") && line.contains("ready: true")));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test public void temporaryHeadlineFailureRetainsAcceptedInputs() throws Exception {
        when(headlineWriter.write(any(), anyList(), any())).thenReturn(
                new HighlightHeadlineWriter.Headline(null, HighlightHeadlineWriter.Origin.MODEL_UNAVAILABLE, "fixture", "signature"),
                new HighlightHeadlineWriter.Headline("孔位怎么反了，怪不得装不进去", HighlightHeadlineWriter.Origin.GENERATED, "fixture", "signature"));
        assertNull(processor.prepare(job).getOutcome());
        try { processor.process(RecordingTaskState.pending(job)); fail("Rejected wording committed as a deliverable"); }
        catch (StreamMoveException expected) { assertTrue(expected.getMessage().contains("headline")); }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(RecordingProgress.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), directory().resolve(".highlight-work/inputs/P01.mp4")));
        verifyZeroInteractions(merger);
        assertEquals(RecordingTaskState.Outcome.DELIVERED, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verify(downloader, times(1)).download(any(), any()); verify(merger, times(1)).mergeWithCover(anyList(), any(), any(), any(), eq(HighlightGame.LOL));
    }

    @Test public void failedEncodingDoesNotCommitPartialOutput() throws Exception {
        doAnswer(call -> {
            Files.write(((File)call.getArgument(1)).toPath(), new byte[]{1}); return false;
        }).when(merger).mergeWithCover(anyList(), any(), any(), any(), eq(HighlightGame.LOL));
        assertNull(processor.prepare(job).getOutcome());
        try { processor.process(RecordingTaskState.pending(job)); fail("encoding failure swallowed"); }
        catch (StreamMoveException expected) { }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(RecordingProgress.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
    }

    @Test public void missingCompletedOutputCannotBeRebuilt() throws Exception {
        assertNull(processor.prepare(job).getOutcome());
        processor.process(RecordingTaskState.pending(job));
        Files.delete(directory().resolve("highlight.mp4"));
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verify(reviewer, times(1)).review(any(), any(), any(), any());
    }

    @Test public void publicationRetrySkipsSuccessfulTargetsAndDoesNotRepeatDownloadOrEditing() throws Exception {
        job.getPublication().setPlatforms(Arrays.asList("WECHAT_VIDEO_WEB", "DOU_YIN_WEB"));
        Uploader first = mock(Uploader.class);
        Uploader second = mock(Uploader.class);
        when(first.upload(any())).thenReturn(true);
        when(second.upload(any())).thenReturn(false, true);
        when(first.getType()).thenReturn("WECHAT_VIDEO_WEB");
        when(second.getType()).thenReturn("DOU_YIN_WEB");
        set(publicationService, "uploaders", Arrays.asList(first, second));
        assertNull(processor.prepare(job).getOutcome());
        try { processor.process(RecordingTaskState.pending(job)); fail("publication failure swallowed"); }
        catch (StreamMoveException expected) { }
        assertTrue(RecordingProgress.loadFromFile(directory().toString()).isFinishPost("WECHAT_VIDEO_WEB"));
        String title = HighlightVideoRenderer.title(directory().resolve("highlight.mp4").toFile());
        assertFalse(Files.exists(directory().resolve(".highlight-work")));
        assertEquals(RecordingTaskState.Outcome.PUBLISHED, processor.process(RecordingTaskState.pending(job)).getOutcome());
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
    }

    private HighlightClipReview acceptedReview() throws Exception {
        HighlightEvidence.Event event = GameHighlightRules.event("assembly", "self", "part", 6, 5);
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

    private RecordingJob job() throws Exception {
        RecordingJob value = new RecordingJob();
        value.setJobId(String.join("", Collections.nCopies(64, "a")));
        value.setStreamerName("neutral");
        value.setRecordedAt("2026-12-11-00-00-00"); value.setGame(HighlightGame.LOL);
        value.setReviewPolicy(policy());
        PublicationPlan publication = new PublicationPlan();
        value.setPublication(publication);
        RecordingJob.Asset asset = new RecordingJob.Asset();
        asset.setUposAuth("temp-token"); asset.setFilename("P01.mp4");
        asset.setDownloadUrl("https://upos-test.bilivideo.com/P01.mp4");
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 86400000);
        asset.setBytes(fixture.length()); asset.setSha256(FileStoreUtil.sha256(fixture));
        value.setVideos(Collections.singletonList(asset));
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
        }).when(merger).mergeWithCover(anyList(), any(), any(), any(), eq(HighlightGame.LOL));
        processor.prepare(job);
        try { processor.process(RecordingTaskState.pending(job)); fail("Truncated deliverable accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("duration")); }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(RecordingProgress.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
    }

    @Test public void unsupportedDestinationIsRejectedBeforeDownload() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("ALI_DRIVER"));
        try { processor.prepare(job); fail("Unregistered uploader accepted"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("destination")); }
        verifyZeroInteractions(downloader);
    }

    @Test public void rejectedDraftTerminatesWithoutPublishingOrFallingBack() throws Exception {
        when(headlineWriter.write(any(), anyList(), any())).thenReturn(
                new HighlightHeadlineWriter.Headline(null, HighlightHeadlineWriter.Origin.DRAFT_REJECTED, "fixture", "signature"));
        processor.prepare(job);
        Logger logger = (Logger) LoggerFactory.getLogger(HighlightProcessor.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertEquals(RecordingTaskState.Outcome.HEADLINE_REJECTED, processor.process(RecordingTaskState.pending(job)).getOutcome());
            assertTrue(logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .anyMatch(line -> line.contains("Highlight production finished") && line.contains("HEADLINE_REJECTED")
                            && line.contains(job.getJobId()) && line.contains("executionMillis")));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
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
        when(first.getType()).thenReturn("WECHAT_VIDEO_WEB");
        when(second.getType()).thenReturn("DOU_YIN_WEB");
        set(publicationService, "uploaders", Arrays.asList(first, second));
        processor.prepare(job);
        try { processor.process(RecordingTaskState.pending(job)); fail("Partial failure must remain pending"); }
        catch (StreamMoveException expected) { assertTrue(expected.getMessage().contains("incomplete")); }
        verify(second).upload(any());
        Files.setLastModifiedTime(descriptor(),
                FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(49)));
        assertEquals(RecordingTaskState.Outcome.PUBLISHED, processor.process(RecordingTaskState.pending(job)).getOutcome());
        // 末个平台成功落盘后，若本地完成记录写入中断，重启仍应报告已发布。
        assertEquals(RecordingTaskState.Outcome.PUBLISHED, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verify(first, times(2)).upload(any());
        verify(second).upload(any());
        verify(downloader).download(any(), any());
        verify(reviewer).review(any(), any(), any(), any());
    }

    @Test public void missingPublicationProgressCannotResetAlreadyDeliveredPlatforms() throws Exception {
        processor.prepare(job);
        processor.process(RecordingTaskState.pending(job));
        Files.delete(directory().resolve("fileStatus.json"));
        assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(RecordingTaskState.pending(job)).getOutcome());
        assertFalse(Files.exists(directory().resolve("fileStatus.json")));
    }

    @Test public void brokenProgressCannotKeepCompletedMediaPendingForever() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("WECHAT_VIDEO_WEB"));
        processor.prepare(job);
        Files.write(directory().resolve("highlight.mp4"), new byte[]{1});
        Files.setLastModifiedTime(descriptor(),
                FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)));
        Path progress = directory().resolve("fileStatus.json");
        for (String invalid : Arrays.asList("{", "{\"finishedPlatforms\":null}")) {
            byte[] bytes = invalid.getBytes(StandardCharsets.UTF_8);
            Files.write(progress, bytes);
            assertEquals(RecordingTaskState.Outcome.INPUT_LOST, processor.process(RecordingTaskState.pending(job)).getOutcome());
            assertArrayEquals(bytes, Files.readAllBytes(progress));
        }
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void expiredFailedPublicationUsesTheSnapshotAndFirstFailure() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("WECHAT_VIDEO_WEB"));
        job.getPublication().setFailedUploadHours(30);
        processor.prepare(job);
        RecordingProgress status = RecordingProgress.loadFromFile(directory().toString());
        status.failPost("WECHAT_VIDEO_WEB", System.currentTimeMillis() - TimeUnit.HOURS.toMillis(31));
        status.failPost("WECHAT_VIDEO_WEB");
        status.writeSelfToFile(directory().toString());
        assertEquals(RecordingTaskState.Outcome.EXPIRED, processor.process(RecordingTaskState.pending(job)).getOutcome());
        verifyZeroInteractions(reviewer, merger);
    }
}
