package com.sh.engine.delivery;

import com.sh.common.delivery.HighlightGame;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.RecordingJobQueue;
import com.sh.common.delivery.HighlightReviewPolicy;
import com.alibaba.fastjson.JSON;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.engine.model.*;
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

public class DriverRecordingDeliveryTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private File directory;
    private StreamerConfig config;
    private RecordingObjectStore store;
    private RecordingJobQueue queue;
    private DriverRecordingDelivery delivery;
    private Field configs;
    private Object previous;

    @Before public void setup() throws Exception {
        directory = temp.newFolder("2026-12-04-18-06-10");
        for (String name : Arrays.asList("P10.mp4", "P02.mp4", "P01.mp4", "highlight.mp4", "带弹幕-P01.mp4")) {
            Files.write(directory.toPath().resolve(name), new byte[]{1});
        }
        store = mock(RecordingObjectStore.class);
        stubUploads();
        queue = mock(RecordingJobQueue.class);
        when(queue.accepting()).thenReturn(true);
        when(queue.submit(any())).thenReturn(true);
        delivery = new DriverRecordingDelivery();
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
            List<RecordingJob.Asset> assets = new ArrayList<>();
            for (File file : files) {
                RecordingJob.Asset asset = new RecordingJob.Asset();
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
        when(queue.accepting()).thenReturn(false, true);
        when(queue.pending(any())).thenReturn(true, false);
        for (int i = 0; i < 2; i++) { assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL)); }
        config.setHighlightUploadPlatforms(Collections.singletonList("BILI_WEB"));
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        config.setHighlightUploadPlatforms(Collections.emptyList());
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        verifyZeroInteractions(store);
    }

    @Test public void redisFailureNeverBlocksOriginalPublicationOrRetriesUpload() throws Exception {
        when(queue.submit(any())).thenThrow(new IllegalStateException());
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        when(queue.accepting()).thenThrow(new IllegalStateException());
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
        RecordingProgress status = new RecordingProgress();
        for (String name : Arrays.asList("P01.mp4", "P02.mp4", "P10.mp4")) {
            status.getMetaMap().put(name, new RecordingProgress.VideoMetaInfo(12, 160, 90, 1000, 1012));
        }
        status.writeSelfToFile(directory.toString());
        RecordingJob.Asset chat = new RecordingJob.Asset();
        chat.setFilename(RecordingJob.DANMAKU_FILE);
        chat.setBytes(1);
        chat.setSha256(String.join("", Collections.nCopies(64, "a")));
        when(store.uploadDanmaku(any(), any())).thenReturn(chat);
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        ArgumentCaptor<RecordingJob> sent = ArgumentCaptor.forClass(RecordingJob.class);
        verify(queue).submit(sent.capture());
        RecordingJob job = sent.getValue();
        job.validate();
        assertEquals(3, job.getDanmakuTracks().size());
        assertEquals(HighlightGame.LOL, job.getGame());
        assertEquals(chat, job.getDanmaku());
    }

    /** 各游戏的精审预算在交付时写入快照，接收端无需重新推算。 */
    @Test public void sendsReviewBudgetForEachGame() {
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.VALORANT));
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.DELTA));
        ArgumentCaptor<RecordingJob> sent = ArgumentCaptor.forClass(RecordingJob.class);
        verify(queue, times(3)).submit(sent.capture());
        List<RecordingJob> jobs = sent.getAllValues();
        assertBudget(jobs.get(0), 8, 600, 120);
        assertBudget(jobs.get(1), 6, 360, 90);
        assertBudget(jobs.get(2), 6, 360, 90);
    }

    /** 检查接收端实际读到的片段数、总时长和单片时长上限。 */
    private void assertBudget(RecordingJob job, int clips, int totalSeconds, int clipSeconds) {
        HighlightReviewPolicy policy = JSON.parseObject(JSON.toJSONString(job), RecordingJob.class).getReviewPolicy();
        policy.validate();
        assertEquals(clips, policy.getMaxClips());
        assertEquals(totalSeconds, policy.getMaxTotalSeconds());
        assertEquals(1, policy.getMinClipSeconds());
        assertEquals(clipSeconds, policy.getMaxClipSeconds());
        assertEquals(7, policy.getMinScore());
    }

    @Test public void sendsOnlyOrderedOriginalsAndPublicationSnapshot() throws Exception {
        config.setCertainBiliCookies("private-override");
        assertTrue(delivery.deliver(directory.toString(), HighlightGame.LOL));
        ArgumentCaptor<RecordingJob> sent = ArgumentCaptor.forClass(RecordingJob.class);
        verify(queue).submit(sent.capture());
        RecordingJob job = sent.getValue();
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
