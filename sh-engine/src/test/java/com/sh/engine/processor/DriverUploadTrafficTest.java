package com.sh.engine.processor;

import com.sh.common.constant.UploadPlatform;
import com.sh.config.manager.StatusManager;
import com.sh.config.manager.CommonParamCache;
import com.sh.engine.processor.uploader.BiliWebUploader;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.uploader.UploadRequest;
import com.sh.common.uploader.Uploader;
import com.sh.common.uploader.PublicationService;
import com.sh.common.service.WeComBotNotifier;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.Semaphore;
import static org.junit.Assert.*;
import com.sh.config.repo.StreamerRepoService;
import com.sh.engine.model.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.mockito.Mockito.*;

public class DriverUploadTrafficTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private final WorkUploadStageProcessor processor = new WorkUploadStageProcessor();
    private final StatusManager status = new StatusManager();
    private final WeComBotNotifier messages = mock(WeComBotNotifier.class);
    private final PublicationService publicationService = new PublicationService();
    private final List<Uploader> uploaders = new ArrayList<>();
    private Method upload;

    @Before public void preparePublication() throws Exception {
        Field registered = PublicationService.class.getDeclaredField("uploaders");
        registered.setAccessible(true);
        registered.set(publicationService, uploaders);
        Field publications = WorkUploadStageProcessor.class.getDeclaredField("publicationService");
        publications.setAccessible(true);
        publications.set(processor, publicationService);
        Field statuses = WorkUploadStageProcessor.class.getDeclaredField("statusManager");
        statuses.setAccessible(true);
        statuses.set(processor, status);
        Field notifications = WorkUploadStageProcessor.class.getDeclaredField("weComBotNotifier");
        notifications.setAccessible(true);
        notifications.set(processor, messages);
        upload = WorkUploadStageProcessor.class.getDeclaredMethod("uploadRecording",
                String.class, String.class, List.class, StreamerConfig.class);
        upload.setAccessible(true);
    }

    private void useUploader(String platform, Uploader uploader) {
        when(uploader.getType()).thenReturn(platform);
        uploaders.clear();
        uploaders.add(uploader);
    }

    @Test public void busyPlatformDoesNotReportFailureOrStartRetention() throws Exception {
        File raw = temp.newFile("P01.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        String path = raw.getParent();
        new RecordingProgress().writeSelfToFile(path);
        Uploader uploader = mock(Uploader.class);
        Semaphore permit = UploadPlatform.ALI_PAN.getUploadSlots();
        useUploader("ALI_PAN", uploader);
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        assertTrue(permit.tryAcquire());
        try {
            upload.invoke(processor, path, "ALI_PAN", Collections.singletonList(raw), config);
            verifyNoInteractions(messages);
            verify(uploader, never()).upload(any());
            assertTrue(RecordingProgress.loadFromFile(path).getFirstPostFailureTimeMap().isEmpty());
            assertFalse(status.isPathOccupied(path, "test"));
        } finally {
            permit.release();
        }
        upload.invoke(processor, path, "ALI_PAN", Collections.singletonList(raw), config);
        verify(messages).sendText(contains("失败"));
        assertTrue(RecordingProgress.loadFromFile(path).getFirstPostFailureTimeMap().containsKey("ALI_PAN"));
    }

    @Test public void overlappingPublicationCannotClearAnotherUploadOrRecordSkippedPlatforms() throws Exception {
        File raw = temp.newFile("P01.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        String path = raw.getParent();
        new RecordingProgress().writeSelfToFile(path);
        Uploader uploader = mock(Uploader.class);
        useUploader("ALI_PAN", uploader);
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        status.lockRecordForSubmission(path, "ALI_PAN");
        try {
            upload.invoke(processor, path, "ALI_PAN", Collections.singletonList(raw), config);
            assertEquals("ALI_PAN", status.getCurPlatform(path));
            useUploader("DOU_YIN_WEB", uploader);
            upload.invoke(processor, path, "DOU_YIN_WEB", Collections.singletonList(raw), config);
            assertFalse(RecordingProgress.loadFromFile(path).isFinishPost("DOU_YIN_WEB"));
            verifyNoInteractions(messages);
            verify(uploader, never()).upload(any());
        } finally {
            status.releaseRecordForSubmission(path);
        }
    }

    @Test public void interruptedPreprocessingMustNotStartPublication() throws Exception {
        Uploader uploader = mock(Uploader.class);
        doAnswer(call -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("cancelled");
        }).when(uploader).preProcess(anyString());
        File video = temp.newFile("P01.mp4");
        Files.write(video.toPath(), new byte[]{1});
        new RecordingProgress().writeSelfToFile(video.getParent());
        Semaphore permit = UploadPlatform.BILI_WEB.getUploadSlots();
        assertEquals(2, permit.availablePermits());
        useUploader("BILI_WEB", uploader);
        UploadRequest request = new UploadRequest(video.getParent(), Collections.singletonList(video), null, null, "test");
        try {
            publicationService.publish("BILI_WEB", request);
            fail("Upload proceeded after cancellation");
        } catch (StreamMoveException error) {
            assertEquals(ErrorCode.PROCESS_LATER, error.getErrorCode());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        verify(uploader, never()).upload(any());
        assertEquals(2, permit.availablePermits());
        assertTrue(RecordingProgress.loadFromFile(video.getParent()).getFirstPostFailureTimeMap().isEmpty());
    }

    @Test public void biliKeepsDeliveredPartOrderEvenWhenFilesWereRewritten() throws Exception {
        File first = temp.newFile("P01.mp4");
        File second = temp.newFile("P02.mp4");
        File clip = temp.newFile("highlight.mp4");
        for (File file : Arrays.asList(first, second, clip)) { Files.write(file.toPath(), new byte[]{1}); }
        assertTrue(second.setLastModified(10000L));
        BiliWebUploader uploader = new BiliWebUploader();
        Field cache = BiliWebUploader.class.getDeclaredField("commonParamCache");
        cache.setAccessible(true);
        cache.set(uploader, mock(CommonParamCache.class));
        Method fetch = BiliWebUploader.class.getDeclaredMethod("fetchUploadVideos", UploadRequest.class);
        fetch.setAccessible(true);
        UploadRequest request = new UploadRequest(first.getParent(), Arrays.asList(first, second, clip), null, null, "test");
        assertEquals(Arrays.asList(clip, first, second), fetch.invoke(uploader, request));
    }

    @Test public void shortVideoTargetsReceiveOnlyExplicitHighlightsAndNeverSubstituteRawVideo() throws Exception {
        File directory = temp.newFolder("2026-12-12-10-00-00");
        File raw = new File(directory, "P01.mp4");
        File clip = new File(directory, "highlight.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        Files.write(clip.toPath(), new byte[]{2});
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        for (String platform : Arrays.asList("DOU_YIN_WEB", "WECHAT_VIDEO_WEB", "MEI_TUAN_VIDEO", "BILI_WEB", "ALI_PAN")) {
            Uploader uploader = mock(Uploader.class);
            when(uploader.upload(any())).thenReturn(true);
            useUploader(platform, uploader);
            new RecordingProgress().writeSelfToFile(directory.toString());
            List<File> mixed = Arrays.asList(raw, clip);
            upload.invoke(processor, directory.toString(), platform, mixed, config);
            ArgumentCaptor<UploadRequest> request = ArgumentCaptor.forClass(UploadRequest.class);
            verify(uploader).upload(request.capture());
            if (platform.equals("BILI_WEB") || platform.equals("ALI_PAN")) {
                assertEquals(mixed, request.getValue().getVideos());
                continue;
            }
            assertEquals(clip, request.getValue().singleVideo());
            new RecordingProgress().writeSelfToFile(directory.toString());
            upload.invoke(processor, directory.toString(), platform, Collections.singletonList(raw), config);
            verify(uploader, times(1)).upload(any());
            assertTrue(RecordingProgress.loadFromFile(directory.toString()).isFinishPost(platform));
        }
    }

    @Test public void countsActualPlatformMediaBytesRatherThanTheSameNamedSource() throws Exception {
        File directory = temp.newFolder();
        File source = new File(directory, "P01.mp4"); Files.write(source.toPath(), new byte[]{1});
        RecordingProgress before = new RecordingProgress();
        RecordingProgress after = new RecordingProgress();
        after.finishUpload("BILI_WEB", "P01.mp4", "remote-id", 1024 * 1024);
        after.writeSelfToFile(directory.toString());
        StreamerRepoService repository = mock(StreamerRepoService.class);
        Field field = WorkUploadStageProcessor.class.getDeclaredField("streamerRepoService");
        field.setAccessible(true); field.set(processor, repository);
        Method account = WorkUploadStageProcessor.class.getDeclaredMethod("recordUploadedTraffic",
                String.class, String.class, RecordingProgress.class, List.class);
        account.setAccessible(true);
        Streamer streamer = new Streamer(); streamer.setName("neutral"); StreamerInfoHolder.addStreamer(streamer);
        try {
            account.invoke(processor, directory.toString(), "BILI_WEB", before, Collections.singletonList(source));
            verify(repository).updateTrafficGB("neutral", 1.0f / 1024);
            account.invoke(processor, directory.toString(), "BILI_WEB", after, Collections.singletonList(source));
            verifyNoMoreInteractions(repository);
        } finally { StreamerInfoHolder.clear(); }
    }
}
