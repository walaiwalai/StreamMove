package com.sh.engine.processor.plugin.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.model.config.StreamerConfig;
import com.sh.engine.constant.*;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.engine.model.*;
import com.sh.engine.task.highlight.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class DriverHighlightDeliveryTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private File directory;
    private StreamerConfig config;
    private RecordingObjectStore store;
    private HighlightTaskQueue queue;
    private DriverHighlightDelivery delivery;
    private Field configs;
    private Object previous;

    @Before public void setup() throws Exception {
        directory = temp.newFolder("2026-12-04-18-06-10");
        for (String name : Arrays.asList("P10.mp4", "P02.mp4", "P01.mp4", "highlight.mp4", "带弹幕-P01.mp4")) {
            Files.write(directory.toPath().resolve(name), new byte[]{1});
        }
        store = mock(RecordingObjectStore.class);
        stubUploads();
        queue = mock(HighlightTaskQueue.class);
        when(queue.isReady()).thenReturn(true);
        when(queue.submit(any())).thenReturn(true);
        delivery = new DriverHighlightDelivery();
        CommonParamCache cache = mock(CommonParamCache.class);
        when(cache.failedUploadHours()).thenReturn(36);
        set(delivery, "commonParamCache", cache);
        set(delivery, "store", store);
        set(delivery, "queue", queue);
        set(delivery, "environment", "test");
        configs = ConfigFetcher.class.getDeclaredField("name2StreamerMap");
        configs.setAccessible(true);
        previous = configs.get(null);
        config = StreamerConfig.builder().name("neutral").build();
        config.setHighlightUploadPlatforms(Collections.singletonList("DOU_YIN_WEB"));
        config.setHighlightCreatorName("public neutral");
        config.setHighlightGamePlayerName("fixture player");
        Streamer streamer = new Streamer();
        streamer.setName("neutral");
        configs.set(null, Collections.singletonMap("neutral", config));
        StreamerInfoHolder.addStreamer(streamer);
    }

    @After public void restoreConfiguration() throws Exception {
        if (configs != null) {
            configs.set(null, previous);
        }
        StreamerInfoHolder.clear();
    }

    private void stubUploads() throws Exception {
        when(store.uploadVideos(anyList(), any())).thenAnswer(call -> {
            List<File> files = call.getArgument(0);
            List<HighlightJob.Asset> assets = new ArrayList<>();
            for (File file : files) {
                HighlightJob.Asset asset = new HighlightJob.Asset();
                asset.setFilename(file.getName());
                asset.setBytes(file.length());
                asset.setSha256(String.join("", Collections.nCopies(64, "f")));
                asset.setUposAuth("test-only-auth");
                asset.setDownloadUrl("https://upos-test.bilivideo.com/fixture");
                asset.setDownloadExpiresAt(Long.MAX_VALUE);
                assets.add(asset);
            }
            return assets;
        });
    }

    @Test public void queueUnavailableOrUnconfiguredNeverUploads() throws Exception {
        when(queue.isReady()).thenReturn(false, true);
        when(queue.full()).thenReturn(true, false);
        when(queue.pending(any())).thenReturn(true, false);
        for (int i = 0; i < 3; i++) { assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL)); }
        config.setHighlightUploadPlatforms(Collections.singletonList("BILI_WEB"));
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        config.setHighlightUploadPlatforms(Collections.emptyList());
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        verifyZeroInteractions(store);
    }

    @Test public void redisFailureNeverBlocksOriginalPublicationOrRetriesUpload() throws Exception {
        when(queue.submit(any())).thenThrow(new IllegalStateException());
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        when(queue.isReady()).thenThrow(new IllegalStateException());
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        verify(store).uploadVideos(anyList(), any());
        verify(queue).submit(any());
    }

    @Test public void uploadFailureNeverEnqueuesPartialRecordingOrDeletesSource() throws Exception {
        doThrow(new IOException()).when(store).uploadVideos(anyList(), any());
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        verify(queue, never()).submit(any());
        verify(store, never()).uploadDanmaku(anyString(), any());
        assertTrue(new File(directory, "P01.mp4").isFile());
    }

    @Test public void simultaneousMergeAndHighlightsDeliverOnceWithPartTimings() throws Exception {
        config.setVideoPlugins(Arrays.asList(HighlightGame.LOL.getPlugin(), ProcessPluginEnum.DAMAKU_MERGE.getType()));
        assertFalse(ProcessPluginEnum.getAllPlugins(config).contains(ProcessPluginEnum.DAMAKU_MERGE.getType()));
        Files.write(directory.toPath().resolve("damaku.txt"), new byte[]{1});
        FileStatusModel status = new FileStatusModel();
        for (String name : Arrays.asList("P01.mp4", "P02.mp4", "P10.mp4")) {
            status.getMetaMap().put(name, new FileStatusModel.VideoMetaInfo(12, 160, 90, 1000, 1012));
        }
        status.writeSelfToFile(directory.toString());
        HighlightJob.Asset chat = new HighlightJob.Asset();
        chat.setFilename(HighlightJob.DANMAKU_FILE);
        chat.setBytes(1);
        chat.setSha256(String.join("", Collections.nCopies(64, "a")));
        when(store.uploadDanmaku(any(), any())).thenReturn(chat);
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        ArgumentCaptor<HighlightJob> sent = ArgumentCaptor.forClass(HighlightJob.class);
        verify(queue).submit(sent.capture());
        HighlightJob job = sent.getValue();
        job.validate();
        assertEquals(3, job.getDanmakuTracks().size());
        assertEquals(HighlightGame.LOL, job.getGame());
        assertEquals(chat, job.getDanmaku());
    }

    @Test public void sendsOnlyOrderedOriginalsAndPublicationSnapshot() throws Exception {
        config.setCertainBiliCookies("private-override");
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        ArgumentCaptor<HighlightJob> sent = ArgumentCaptor.forClass(HighlightJob.class);
        verify(queue).submit(sent.capture());
        HighlightJob job = sent.getValue();
        job.validate();
        assertEquals(3, job.getVideos().size());
        assertEquals("P01.mp4", job.getVideos().get(0).getFilename());
        assertEquals("P02.mp4", job.getVideos().get(1).getFilename());
        assertEquals("P10.mp4", job.getVideos().get(2).getFilename());
        verify(store).uploadDanmaku(job.getJobId(), directory);
        verify(store).uploadVideos(anyList(), eq("private-override"));
        assertEquals(36, job.getPublication().getFailedUploadHours());
        assertEquals(Collections.singletonList("DOU_YIN_WEB"), job.getPublication().getPlatforms());
        assertEquals("public neutral", job.getCreatorName());
        assertEquals("fixture player", job.getGamePlayerName());
        String wire = JSON.toJSONString(job);
        assertFalse(wire.contains("private-override"));
        assertFalse(wire.contains("candidates"));
        assertFalse(wire.contains(directory.toString()));
        assertFalse(new File(directory, ".highlight-work").exists());
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
