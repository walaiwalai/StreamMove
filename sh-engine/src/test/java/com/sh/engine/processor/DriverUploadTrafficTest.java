package com.sh.engine.processor;

import com.sh.config.manager.StatusManager;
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
    @Test public void shortVideoTargetsReceiveOnlyExplicitHighlightsAndNeverSubstituteRawVideo() throws Exception {
        File directory = temp.newFolder("2026-12-12-10-00-00");
        File raw = new File(directory, "P01.mp4");
        File clip = new File(directory, "highlight.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        Files.write(clip.toPath(), new byte[]{2});
        WorkUploadStageProcessor processor = new WorkUploadStageProcessor();
        Field statuses = WorkUploadStageProcessor.class.getDeclaredField("statusManager");
        statuses.setAccessible(true);
        statuses.set(processor, new StatusManager());
        Field messages = WorkUploadStageProcessor.class.getDeclaredField("msgSendService");
        messages.setAccessible(true);
        messages.set(processor, mock(MsgSendService.class));
        Method upload = WorkUploadStageProcessor.class.getDeclaredMethod("uploadRecording",
                String.class, String.class, List.class, StreamerConfig.class);
        upload.setAccessible(true);
        Field uploaders = UploaderFactory.class.getDeclaredField("uploaderMap");
        Field permits = UploaderFactory.class.getDeclaredField("uploaderSemaphoreMap");
        uploaders.setAccessible(true);
        permits.setAccessible(true);
        Object originalUploaders = uploaders.get(null);
        Object originalPermits = permits.get(null);
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        try {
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
        } finally {
            uploaders.set(null, originalUploaders);
            permits.set(null, originalPermits);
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
        WorkUploadStageProcessor processor = new WorkUploadStageProcessor();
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
