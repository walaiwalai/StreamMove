package com.sh.task.worker;

import com.sh.common.model.storage.RecordingProgress.RecordingStatus;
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
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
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
        root = temp.newFolder("download").toPath();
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
        processor.prepare(job);
        assertEquals(RecordingStatus.DELIVERED, processor.process(job));
        Path inputs = directory();
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), inputs.resolve("P01.mp4")));
        String subtitles = new String(Files.readAllBytes(inputs.resolve(".highlight-work/P01.mp4.ass")), StandardCharsets.UTF_8);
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
        processor.prepare(job);
        Path work = Files.createDirectories(directory().resolve(".highlight-work"));
        Files.write(work.resolve("recall.json"), new byte[]{1});
        verifyZeroInteractions(timeline);
        assertEquals(RecordingStatus.NO_HIGHLIGHT, processor.process(job));
        assertFalse(Files.exists(directory().resolve("P01.mp4")));
        assertFalse(Files.exists(work));
        assertEquals(RecordingStatus.NO_HIGHLIGHT, files.load(job).getRecordingStatus());
        assertEquals(RecordingStatus.NO_HIGHLIGHT, processor.prepare(job));
        assertEquals(RecordingStatus.NO_HIGHLIGHT, processor.process(job));
        verify(downloader).download(any(), any());
        ArgumentCaptor<HighlightProcessContext> input = ArgumentCaptor.forClass(HighlightProcessContext.class);
        verify(timeline).scan(input.capture(), eq(HighlightGame.LOL), anyList());
        assertEquals(directory().resolve("P01.mp4").toFile(), input.getValue().getSourceVideos().get(0));
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void unavailableUposVideoEndsThisBatchWithoutEditing() throws Exception {
        doReturn(false).when(downloader).download(any(), any());
        assertEquals(RecordingStatus.INPUT_LOST, processor.prepare(job));
        assertEquals(RecordingStatus.INPUT_LOST, files.load(job).getRecordingStatus());
        verifyZeroInteractions(reviewer, merger);
    }


    @Test public void editingCannotDownloadAnUnpreparedJob() throws Exception {
        try { processor.process(job); fail("Unprepared job accepted"); }
        catch (IOException expected) { assertFalse(Files.exists(progressFile())); }
        verifyZeroInteractions(downloader, reviewer, merger);
    }

    @Test public void rejectsUnsafeNamesAndOccupiedDriverRecordBeforeDownload() throws Exception {
        for (String unsafe : Arrays.asList("..", "../outside", "/outside", "a\\b", ".hidden")) {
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
        files.begin(job);
        Path work = directory();
        Files.copy(fixture.toPath(), Files.createDirectories(work).resolve("P01.mp4.part"));
        set(processor, "downloader", new RecordingDownloader());
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), directory().resolve("P01.mp4")));
    }

    @Test public void differentJobCannotTakeOverADownloadInProgress() throws Exception {
        files.begin(job);
        Path original = Files.write(directory().resolve("P01.mp4.part"), new byte[]{1});
        job.setJobId(String.format("%064x", 2));
        try { processor.prepare(job); fail("Conflicting request accepted"); }
        catch (IOException expected) { assertArrayEquals(new byte[]{1}, Files.readAllBytes(original)); }
        verifyZeroInteractions(downloader);
    }

    @Test public void rechecksStreamerDirectoryBeforeMarkingReady() throws Exception {
        Path outside = temp.newFolder("other-recording").toPath();
        doAnswer(call -> {
            Path target = call.getArgument(1);
            Files.copy(fixture.toPath(), target);
            Files.move(directory().getParent(), root.resolve("moved"));
            Files.createSymbolicLink(directory().getParent(), outside);
            return true;
        }).when(downloader).download(any(), any());
        try { processor.prepare(job); fail("Linked directory accepted"); }
        catch (IOException expected) { assertFalse(Files.exists(outside.resolve(job.getRecordedAt()))); }
    }

    @Test public void refusesLinkedPartialFileBeforeDownload() throws Exception {
        files.begin(job);
        Files.createSymbolicLink(directory().resolve("P01.mp4.part"), fixture.toPath());
        try { processor.prepare(job); fail("Linked input accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("linked")); }
        verifyZeroInteractions(downloader);
    }

    @Test public void refusesMetadataLinkedDuringDownloadBeforeSaving() throws Exception {
        Path outside = temp.newFolder("other-recording").toPath();
        doAnswer(call -> {
            Files.copy(fixture.toPath(), (Path) call.getArgument(1));
            Files.createSymbolicLink(directory().resolve(".record-meta"), outside);
            return true;
        }).when(downloader).download(any(), any());
        try { processor.prepare(job); fail("Linked metadata accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("linked")); }
        assertEquals(0, outside.toFile().list().length);
        assertEquals(RecordingStatus.DOWNLOADING, RecordingProgress.loadFromFile(directory().toString()).getRecordingStatus());
    }

    @Test public void refusesAnotherRecordingsMediaAsCompletedOutput() throws Exception {
        processor.prepare(job);
        Files.createSymbolicLink(directory().resolve("highlight.mp4"), fixture.toPath());
        try { processor.process(job); fail("Linked media accepted as completed output"); }
        catch (IOException expected) { assertTrue(Files.isRegularFile(directory().resolve("P01.mp4"))); }
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void restoresFromFileStatusAndExpiresOnlyTheOwnedRecording() throws Exception {
        job.setStreamerName("主播（测试）");
        job.setCreatorName("公开昵称");
        processor.prepare(job);
        assertEquals(Collections.singletonList(job), files.pending());
        assertEquals(RecordingStatus.DELIVERED, processor.process(files.pending().get(0)));
        assertTrue(files.pending().isEmpty());
        assertFalse(Files.exists(directory().resolve("P01.mp4")));
        assertFalse(Files.exists(directory().resolve(".record-meta").resolve(job.getJobId() + ".json")));
        Path output = directory().resolve("highlight.mp4");
        assertEquals("孔位怎么反了，怪不得装不进去", HighlightVideoRenderer.title(output.toFile()));
        assertFalse(Files.exists(root.resolve(job.getJobId()).resolve(job.getRecordedAt())));
        Path sibling = Files.createDirectories(directory().resolveSibling("2026-12-11-00-01-00"));
        Path other = Files.write(sibling.resolve("highlight.mp4"), new byte[]{2});
        byte[] unrelated = new byte[(int) fixture.length()];
        Path original = Files.write(directory().resolve("P01.mp4"), unrelated);
        Path cover = Files.createDirectory(directory().resolve("WECHAT_VIDEO_WEB-cover"));
        Files.write(cover.resolve("highlight#1.jpg"), new byte[]{3});
        Path metadata = Files.write(directory().resolve(".record-meta/original.json"), new byte[]{4});
        Path otherCover = Files.createDirectory(directory().resolve("DOU_YIN_WEB-cover"));
        Path image = Files.write(otherCover.resolve("P01#1.jpg"), new byte[]{5});
        files.cleanup(Collections.emptySet());
        assertTrue(Files.isRegularFile(output));
        ageProgress();
        files.cleanup(Collections.singleton(job.getJobId()));
        assertTrue(Files.isRegularFile(output));
        files.cleanup(Collections.emptySet());
        assertFalse(Files.exists(output));
        assertFalse(Files.exists(progressFile()));
        assertFalse(Files.exists(directory().resolve(".record-meta/edition.json")));
        assertFalse(Files.exists(directory().resolve(".record-meta/review-audit.zip")));
        assertFalse(Files.exists(cover));
        assertTrue(files.pending().isEmpty());
        assertArrayEquals(new byte[]{4}, Files.readAllBytes(metadata));
        assertArrayEquals(new byte[]{5}, Files.readAllBytes(image));
        assertArrayEquals(unrelated, Files.readAllBytes(original));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(other));
    }

    @Test public void conflictingRetryRejectsDifferentAssets() throws Exception {
        processor.prepare(job);
        job.getVideos().get(0).setSha256(String.join("", Collections.nCopies(64, "f")));
        try { processor.prepare(job); fail("different assets accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("identity conflicts")); }
        verify(downloader, times(1)).download(any(), any());
    }

    @Test public void missingEntireBatchDoesNotRecreateItOrContactRedis() throws Exception {
        processor.prepare(job);
        FileUtils.deleteDirectory(directory().getParent().toFile());
        assertTrue(files.pending().isEmpty());
        assertFalse(Files.exists(directory()));
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void lostProgressBeforeEditingCannotRestartIntakeOverExistingMedia() throws Exception {
        processor.prepare(job);
        Files.delete(progressFile());
        try { processor.prepare(job); fail("Recording adopted without ownership"); }
        catch (IOException expected) { assertTrue(Files.exists(directory().resolve("P01.mp4"))); }
        assertTrue(files.pending().isEmpty());
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer);
    }

    @Test public void missingPendingMediaCannotBeDownloadedAgain() throws Exception {
        processor.prepare(job);
        Files.delete(directory().resolve("P01.mp4"));
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        assertEquals(RecordingStatus.INPUT_LOST, processor.process(job));
        verify(downloader, times(1)).download(any(), any());
        verifyZeroInteractions(reviewer);
    }

    @Test public void durableInputAndReentryDoNotRepeatEditing() throws Exception {
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        assertTrue(Files.isRegularFile(progressFile()));
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), directory().resolve("P01.mp4")));
        assertFalse(new String(Files.readAllBytes(progressFile())).contains("temp-token"));
        assertEquals(RecordingStatus.DELIVERED, processor.process(job));
        assertEquals(RecordingStatus.DELIVERED, processor.process(job));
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
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        processor.process(job);
        job.getVideos().get(0).setDownloadUrl("https://upos-test.bilivideo.com/renewed?signature=private");
        job.getVideos().get(0).setDownloadExpiresAt(1);
        assertEquals(RecordingStatus.DELIVERED, processor.prepare(job));
        assertEquals(RecordingStatus.DELIVERED, processor.process(job));
        verify(downloader, times(1)).download(any(), any());
        job.getVideos().get(0).setSha256(String.join("", Collections.nCopies(64, "f")));
        byte[] before = Files.readAllBytes(progressFile());
        assertEquals(RecordingStatus.EXPIRED, processor.prepare(job));
        assertArrayEquals(before, Files.readAllBytes(progressFile()));
        verify(downloader, times(1)).download(any(), any());
    }

    @Test public void expiredAcceptedTaskKeepsItsOriginalDeadlineAfterProgressWrites() throws Exception {
        processor.prepare(job);
        RecordingProgress status = files.load(job);
        status.setAcceptedAt(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25));
        status.writeSelfToFile(directory().toString());
        assertEquals(RecordingStatus.EXPIRED, processor.process(job));
        verifyZeroInteractions(reviewer, merger);
    }

    @Test public void lostInputAfterDownloadTerminatesWithoutDownloadOrRebuild() throws Exception {
        doThrow(new IOException("review service failed")).when(reviewer).review(any(), any(), any(), any());
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        try { processor.process(job); fail("review failure swallowed"); } catch (IOException expected) { }
        Files.delete(directory().resolve("P01.mp4"));
        assertEquals(RecordingStatus.INPUT_LOST, processor.process(job));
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
        assertEquals(RecordingStatus.DOWNLOADING, files.load(job).getRecordingStatus());
        assertTrue(files.pending().isEmpty());
    }

    @Test public void intakeLogsOnlyVerifiedInputsWithoutCredentials() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(RecordingTaskProcessor.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertEquals(RecordingStatus.READY, processor.prepare(job));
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
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        try { processor.process(job); fail("Rejected wording committed as a deliverable"); }
        catch (StreamMoveException expected) { assertTrue(expected.getMessage().contains("headline")); }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(RecordingProgress.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
        assertTrue(RecordingDownloader.valid(job.getVideos().get(0), directory().resolve("P01.mp4")));
        verifyZeroInteractions(merger);
        assertEquals(RecordingStatus.DELIVERED, processor.process(job));
        verify(downloader, times(1)).download(any(), any()); verify(merger, times(1)).mergeWithCover(anyList(), any(), any(), any(), eq(HighlightGame.LOL));
    }

    @Test public void failedEncodingDoesNotCommitPartialOutput() throws Exception {
        doAnswer(call -> {
            Files.write(((File)call.getArgument(1)).toPath(), new byte[]{1}); return false;
        }).when(merger).mergeWithCover(anyList(), any(), any(), any(), eq(HighlightGame.LOL));
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        try { processor.process(job); fail("encoding failure swallowed"); }
        catch (StreamMoveException expected) { }
        assertFalse(Files.exists(directory().resolve("highlight.mp4")));
        assertFalse(RecordingProgress.loadFromFile(directory().toString()).isFinishedPlugin(job.getGame().getPlugin()));
    }

    @Test public void missingCompletedOutputCannotBeRebuilt() throws Exception {
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        processor.process(job);
        RecordingProgress ready = files.load(job);
        ready.setRecordingStatus(RecordingStatus.READY);
        ready.writeSelfToFile(directory().toString());
        Files.delete(directory().resolve("highlight.mp4"));
        assertEquals(RecordingStatus.INPUT_LOST, processor.process(job));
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
        assertEquals(RecordingStatus.READY, processor.prepare(job));
        try { processor.process(job); fail("publication failure swallowed"); }
        catch (StreamMoveException expected) { }
        assertTrue(RecordingProgress.loadFromFile(directory().toString()).isFinishPost("WECHAT_VIDEO_WEB"));
        String title = HighlightVideoRenderer.title(directory().resolve("highlight.mp4").toFile());
        assertFalse(Files.exists(directory().resolve(".highlight-work")));
        assertEquals(RecordingStatus.PUBLISHED, processor.process(job));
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

    private Path progressFile() { return directory().resolve("fileStatus.json"); }
    private Path directory() { return root.resolve(job.getStreamerName()).resolve(job.getRecordedAt()); }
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
        try { processor.process(job); fail("Truncated deliverable accepted"); }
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

    @Test public void clipFactsTitleReachesCoverMediaAndPublicationExactlyOnce() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("WECHAT_VIDEO_WEB"));
        Uploader uploader = mock(Uploader.class);
        when(uploader.getType()).thenReturn("WECHAT_VIDEO_WEB");
        when(uploader.upload(any())).thenReturn(true);
        set(publicationService, "uploaders", Collections.singletonList(uploader));
        String title = "英雄联盟｜neutral｜这波拿下2次击杀";
        when(headlineWriter.write(any(), anyList(), any())).thenReturn(
                new HighlightHeadlineWriter.Headline(title, HighlightHeadlineWriter.Origin.CLIP_FACTS, "fixture", "signature"));
        processor.prepare(job);
        assertEquals(RecordingStatus.PUBLISHED, processor.process(job));
        assertEquals(RecordingStatus.PUBLISHED, processor.process(job));
        verify(coverSelector).select(any(), any(), eq(title), any(), any());
        assertEquals(title, HighlightVideoRenderer.title(directory().resolve("highlight.mp4").toFile()));
        ArgumentCaptor<UploadRequest> sent = ArgumentCaptor.forClass(UploadRequest.class);
        verify(uploader).upload(sent.capture());
        assertEquals(title, sent.getValue().getMetadata().getTitle());
        verify(headlineWriter).write(any(), anyList(), any());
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
        try { processor.process(job); fail("Partial failure must remain pending"); }
        catch (StreamMoveException expected) { assertTrue(expected.getMessage().contains("incomplete")); }
        verify(second).upload(any());
        RecordingProgress retry = files.load(job);
        retry.setAcceptedAt(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(49));
        retry.writeSelfToFile(directory().toString());
        assertEquals(RecordingStatus.PUBLISHED, processor.process(job));
        // 末个平台成功落盘后，若本地完成记录写入中断，重启仍应报告已发布。
        RecordingProgress published = files.load(job);
        published.setRecordingStatus(RecordingStatus.READY);
        published.writeSelfToFile(directory().toString());
        assertEquals(RecordingStatus.PUBLISHED, processor.process(job));
        verify(first, times(2)).upload(any());
        verify(second).upload(any());
        verify(downloader).download(any(), any());
        verify(reviewer).review(any(), any(), any(), any());
    }

    @Test public void missingPublicationProgressCannotResetAlreadyDeliveredPlatforms() throws Exception {
        processor.prepare(job);
        processor.process(job);
        Files.delete(progressFile());
        try { processor.process(job); fail("Missing progress accepted"); }
        catch (IOException expected) { assertFalse(Files.exists(progressFile())); }
        assertTrue(files.pending().isEmpty());
    }

    @Test public void brokenProgressCannotOverwriteMediaOrBlockOtherRecordings() throws Exception {
        processor.prepare(job);
        Path output = Files.write(directory().resolve("highlight.mp4"), new byte[]{1});
        Path progress = progressFile();
        for (String invalid : Arrays.asList("{", "{\"finishedPlatforms\":null}")) {
            byte[] bytes = invalid.getBytes(StandardCharsets.UTF_8);
            Files.write(progress, bytes);
            ageProgress();
            assertTrue(files.pending().isEmpty());
            files.cleanup(Collections.emptySet());
            try { processor.prepare(job); fail("Corrupt progress replaced"); }
            catch (IOException expected) { assertArrayEquals(bytes, Files.readAllBytes(progress)); }
            assertTrue(Files.exists(output));
        }
        job.setRecordedAt("2026-12-12-01-02-03");
        job.setJobId(String.format("%064x", 42));
        processor.prepare(job);
        assertEquals(Collections.singletonList(job), files.pending());
        verifyZeroInteractions(reviewer, merger);
    }

    private void ageProgress() throws IOException {
        Files.setLastModifiedTime(progressFile(), FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)));
    }

    @Test public void expiredFailedPublicationUsesTheSnapshotAndFirstFailure() throws Exception {
        job.getPublication().setPlatforms(Collections.singletonList("WECHAT_VIDEO_WEB"));
        job.getPublication().setFailedUploadHours(30);
        processor.prepare(job);
        RecordingProgress status = RecordingProgress.loadFromFile(directory().toString());
        status.failPost("WECHAT_VIDEO_WEB", System.currentTimeMillis() - TimeUnit.HOURS.toMillis(31));
        status.failPost("WECHAT_VIDEO_WEB");
        status.writeSelfToFile(directory().toString());
        assertEquals(RecordingStatus.EXPIRED, processor.process(job));
        verifyZeroInteractions(reviewer, merger);
    }
}
