package com.sh.engine.processor;

import com.sh.config.manager.StatusManager;
import com.sh.config.manager.CommonParamCache;
import com.sh.engine.processor.uploader.BiliWebUploader;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.engine.processor.uploader.UploadRequest;
import com.sh.engine.processor.uploader.Uploader;
import com.sh.engine.processor.uploader.UploaderFactory;
import com.sh.message.service.MsgSendService;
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
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private final WorkUploadStageProcessor processor = new WorkUploadStageProcessor();
    private final StatusManager status = new StatusManager();
    private final MsgSendService messages = mock(MsgSendService.class);
    private Field uploaders;
    private Field permits;
    private Object originalUploaders;
    private Object originalPermits;
    private Method upload;

    @Before public void preparePublication() throws Exception {
        uploaders = UploaderFactory.class.getDeclaredField("uploaderMap");
        permits = UploaderFactory.class.getDeclaredField("uploaderSemaphoreMap");
        uploaders.setAccessible(true);
        permits.setAccessible(true);
        originalUploaders = uploaders.get(null);
        originalPermits = permits.get(null);
        Field statuses = WorkUploadStageProcessor.class.getDeclaredField("statusManager");
        statuses.setAccessible(true);
        statuses.set(processor, status);
        Field notifications = WorkUploadStageProcessor.class.getDeclaredField("msgSendService");
        notifications.setAccessible(true);
        notifications.set(processor, messages);
        upload = WorkUploadStageProcessor.class.getDeclaredMethod("uploadRecording",
                String.class, String.class, List.class, StreamerConfig.class);
        upload.setAccessible(true);
    }

    @After public void restorePublication() throws Exception {
        uploaders.set(null, originalUploaders);
        permits.set(null, originalPermits);
    }

    @Test public void busyPlatformDoesNotReportFailureOrStartRetention() throws Exception {
        File raw = temp.newFile("P01.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        String path = raw.getParent();
        new FileStatusModel().writeSelfToFile(path);
        Uploader uploader = mock(Uploader.class);
        Semaphore permit = new Semaphore(0);
        uploaders.set(null, Collections.singletonMap("ALI_PAN", uploader));
        permits.set(null, Collections.singletonMap("ALI_PAN", permit));
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        upload.invoke(processor, path, "ALI_PAN", Collections.singletonList(raw), config);
        verifyNoInteractions(messages, uploader);
        assertTrue(FileStatusModel.loadFromFile(path).getFirstPostFailureTimeMap().isEmpty());
        assertFalse(status.isPathOccupied(path, "test"));
        permit.release();
        upload.invoke(processor, path, "ALI_PAN", Collections.singletonList(raw), config);
        verify(messages).sendText(contains("失败"));
        assertTrue(FileStatusModel.loadFromFile(path).getFirstPostFailureTimeMap().containsKey("ALI_PAN"));
    }

    @Test public void overlappingPublicationCannotClearAnotherUploadOrRecordSkippedPlatforms() throws Exception {
        File raw = temp.newFile("P01.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        String path = raw.getParent();
        new FileStatusModel().writeSelfToFile(path);
        Uploader uploader = mock(Uploader.class);
        uploaders.set(null, Collections.singletonMap("ALI_PAN", uploader));
        permits.set(null, Collections.singletonMap("ALI_PAN", new Semaphore(0)));
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        status.lockRecordForSubmission(path, "ALI_PAN");
        try {
            upload.invoke(processor, path, "ALI_PAN", Collections.singletonList(raw), config);
            assertEquals("ALI_PAN", status.getCurPlatform(path));
            uploaders.set(null, Collections.singletonMap("DOU_YIN_WEB", uploader));
            upload.invoke(processor, path, "DOU_YIN_WEB", Collections.singletonList(raw), config);
            assertFalse(FileStatusModel.loadFromFile(path).isFinishPost("DOU_YIN_WEB"));
            verifyNoInteractions(messages, uploader);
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
        new FileStatusModel().writeSelfToFile(video.getParent());
        Semaphore permit = new Semaphore(1);
        uploaders.set(null, Collections.singletonMap("BILI_WEB", uploader));
        permits.set(null, Collections.singletonMap("BILI_WEB", permit));
        UploadRequest request = new UploadRequest(video.getParent(), Collections.singletonList(video), null, null, "test");
        try {
            UploaderFactory.publish("BILI_WEB", request);
            fail("Upload proceeded after cancellation");
        } catch (StreamerRecordException error) {
            assertEquals(ErrorEnum.PROCESS_LATER, error.getErrorEnum());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        verify(uploader, never()).upload(any());
        assertEquals(1, permit.availablePermits());
        assertTrue(FileStatusModel.loadFromFile(video.getParent()).getFirstPostFailureTimeMap().isEmpty());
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
            uploaders.set(null, Collections.singletonMap(platform, uploader));
            permits.set(null, Collections.singletonMap(platform, new Semaphore(1)));
            new FileStatusModel().writeSelfToFile(directory.toString());
            List<File> mixed = Arrays.asList(raw, clip);
            upload.invoke(processor, directory.toString(), platform, mixed, config);
            ArgumentCaptor<UploadRequest> request = ArgumentCaptor.forClass(UploadRequest.class);
            verify(uploader).upload(request.capture());
            if (platform.equals("BILI_WEB") || platform.equals("ALI_PAN")) {
                assertEquals(mixed, request.getValue().getVideos());
                continue;
            }
            assertEquals(clip, request.getValue().singleVideo());
            new FileStatusModel().writeSelfToFile(directory.toString());
            upload.invoke(processor, directory.toString(), platform, Collections.singletonList(raw), config);
            verify(uploader, times(1)).upload(any());
            assertTrue(FileStatusModel.loadFromFile(directory.toString()).isFinishPost(platform));
        }
    }

    @Test public void countsActualPlatformMediaBytesRatherThanTheSameNamedSource() throws Exception {
        File directory = temp.newFolder();
        File source = new File(directory, "P01.mp4"); Files.write(source.toPath(), new byte[]{1});
        FileStatusModel before = new FileStatusModel();
        FileStatusModel after = new FileStatusModel();
        after.finishUpload("BILI_WEB", "P01.mp4", "remote-id", 1024 * 1024);
        after.writeSelfToFile(directory.toString());
        StreamerRepoService repository = mock(StreamerRepoService.class);
        Field field = WorkUploadStageProcessor.class.getDeclaredField("streamerRepoService");
        field.setAccessible(true); field.set(processor, repository);
        Method account = WorkUploadStageProcessor.class.getDeclaredMethod("recordUploadedTraffic",
                String.class, String.class, FileStatusModel.class, List.class);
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
