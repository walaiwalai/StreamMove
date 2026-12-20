package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import com.alibaba.fastjson.JSON;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.model.config.StreamerConfig;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.*;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.task.highlight.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class DriverHighlightDeliveryTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private HighlightProcessContext context;
    private final HighlightTimelineProvider timeline = mock(HighlightTimelineProvider.class);
    private CandidateRecallPlanner planner;
    private CandidateMediaCutter cutter;
    private CandidateObjectStore store;
    private HighlightTaskQueue queue;
    private DriverHighlightDelivery delivery;
    private Field configs;
    private Object previous;

    @Before public void setup() throws Exception {
        File directory = temp.newFolder("2026-12-04-18-06-10");
        File source = new File(directory, "P01.mp4");
        Files.write(source.toPath(), new byte[]{1});
        context = new HighlightProcessContext(directory.toString(),
                Collections.singletonList(source), new File(directory, "work"));
        Files.createDirectories(context.getWorkDirectory().toPath());
        planner = mock(CandidateRecallPlanner.class);
        when(planner.recall(eq(context), anyList(), anyList(), eq(HighlightGame.LOL), any())).thenReturn(Collections.singletonList(
                new CandidateRecallPlanner.Window(0, 20, 1, "event")));
        cutter = mock(CandidateMediaCutter.class);
        HighlightJob.Candidate first = candidate("c001"), second = candidate("c002");
        when(cutter.cut(eq(context.getWorkDirectory().toPath()), anyList(), anyList())).thenReturn(Arrays.asList(first, second));
        store = mock(CandidateObjectStore.class);
        stubUploads();
        doAnswer(call -> {
            List<HighlightJob.Asset> assets = call.getArgument(0);
            for (HighlightJob.Asset asset : assets) {
                asset.setDownloadUrl("https://download.example.test/" + asset.getFilename());
                asset.setDownloadExpiresAt(System.currentTimeMillis() + 86400000);
            }
            return null;
        }).when(store).authorize(any());
        queue = mock(HighlightTaskQueue.class);
        when(queue.isReady()).thenReturn(true);
        when(queue.submit(any())).thenReturn(true);
        delivery = new DriverHighlightDelivery();
        CommonParamCache cache = mock(CommonParamCache.class);
        when(cache.failedUploadHours()).thenReturn(36);
        set(delivery, "commonParamCache", cache);
        set(delivery, "planner", planner);
        set(delivery, "clock", mock(SeiMediaClock.class));
        set(delivery, "cutter", cutter);
        set(delivery, "store", store);
        set(delivery, "queue", queue);
        set(delivery, "environment", "test");
        configs = ConfigFetcher.class.getDeclaredField("name2StreamerMap");
        configs.setAccessible(true);
        previous = configs.get(null);
        StreamerConfig config = StreamerConfig.builder().name("neutral").build();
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
        when(store.upload(anyString(), any(File.class))).thenAnswer(call -> {
            File file = call.getArgument(1);
            String jobId = call.getArgument(0);
            HighlightJob.Asset asset = new HighlightJob.Asset();
            asset.setKey("candidates/" + jobId + "/" + file.getName());
            asset.setFilename(file.getName());
            asset.setBytes(1);
            asset.setSha256(jobId);
            return asset;
        });
        when(store.upload(anyString(), argThat(file -> file != null && file.getName().equals("c002.mp4"))))
                .thenThrow(new IOException("transport interrupted")).thenAnswer(call -> {
                    HighlightJob.Asset asset = new HighlightJob.Asset();
                    String id = call.getArgument(0);
                    asset.setKey("candidates/" + id + "/c002.mp4");
                    asset.setFilename("c002.mp4");
                    asset.setBytes(1);
                    asset.setSha256(id);
                    return asset;
                });
    }

    @Test public void workerLostDuringScanSkipsWithoutSubmitting() throws Exception {
        when(queue.isReady()).thenReturn(true, false);
        when(timeline.scan(eq(context), eq(HighlightGame.LOL), anyList())).thenThrow(new IOException("worker unavailable"));
        assertTrue(delivery.deliver(context, HighlightGame.LOL, timeline));
        verify(queue, never()).submit(any());
    }

    @Test public void workerLostDuringCutSkipsBeforeUploading() throws Exception {
        when(queue.isReady()).thenReturn(true, false);
        assertTrue(delivery.deliver(context, HighlightGame.LOL, timeline));
        verify(cutter).cut(eq(context.getWorkDirectory().toPath()), anyList(), anyList());
        verifyZeroInteractions(store);
        verify(queue, never()).submit(any());
    }

    @Test public void failedReadinessCheckRetainsThePreparedCutForRetry() throws Exception {
        IllegalStateException unavailable = new IllegalStateException("Redis unavailable");
        when(queue.isReady()).thenReturn(true).thenThrow(unavailable);
        try {
            delivery.deliver(context, HighlightGame.LOL, timeline);
            fail("Redis error treated as offline");
        } catch (IllegalStateException expected) {
            assertSame(unavailable, expected);
        }
        verifyZeroInteractions(store);
        verify(queue, never()).submit(any());
        assertTrue(new File(context.getWorkDirectory(), "job.json").isFile());
    }

    @Test public void offlineSkipsBeforeAnyRecognitionOrUpload() throws Exception {
        when(queue.isReady()).thenReturn(false);
        assertTrue(delivery.deliver(context, HighlightGame.LOL, timeline));
        verifyZeroInteractions(timeline, planner, cutter, store);
        verify(queue, never()).requireCapacity();
    }

    @Test public void invalidDestinationFailsBeforeRecognition() throws Exception {
        ConfigFetcher.getStreamerInfoByName("neutral").setHighlightUploadPlatforms(Collections.singletonList("BILI_WEB"));
        try { delivery.deliver(context, HighlightGame.LOL, timeline); fail("unsupported destination accepted"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("destination")); }
        verifyZeroInteractions(timeline, planner, cutter, store);
    }

    @Test public void partialUploadResumesPreparedBatchWithoutRecallOrRecutting() throws Exception {
        try {
            delivery.deliver(context, HighlightGame.LOL, timeline);
            fail("failed upload was accepted");
        } catch (IOException expected) {
            assertEquals("transport interrupted", expected.getMessage());
        }
        HighlightJob saved = JSON.parseObject(new String(Files.readAllBytes(new File(context.getWorkDirectory(), "job.json").toPath()),
                StandardCharsets.UTF_8), HighlightJob.class);
        assertEquals("public neutral", saved.contentContext().getCreator());
        assertEquals("fixture player", saved.getGamePlayerName());
        assertEquals(HighlightGame.LOL, saved.contentContext().getGame());
        ConfigFetcher.getStreamerInfoByName("neutral").setHighlightCreatorName("renamed after preparation");
        assertNotNull(saved.getCandidates().get(0).getVideo());
        assertNull(saved.getCandidates().get(1).getVideo());
        assertTrue(delivery.deliver(context, HighlightGame.LOL, timeline));
        verify(queue, times(1)).requireCapacity();
        verify(timeline, times(1)).scan(eq(context), eq(HighlightGame.LOL), anyList());
        verify(planner, times(1)).recall(eq(context), anyList(), anyList(), eq(HighlightGame.LOL), any());
        verify(cutter, times(1)).cut(eq(context.getWorkDirectory().toPath()), anyList(), anyList());
        verify(store, times(1)).upload(anyString(), argThat(file -> file != null && file.getName().equals("c001.mp4")));
        ArgumentCaptor<HighlightJob> submitted = ArgumentCaptor.forClass(HighlightJob.class);
        verify(queue, times(1)).submit(submitted.capture());
        HighlightJob wire = JSON.parseObject(JSON.toJSONString(submitted.getValue()), HighlightJob.class);
        wire.validate();
        assertEquals(36, wire.getPublication().getFailedUploadHours());
        assertEquals("test", wire.getProducerId());
        assertEquals(2, wire.assets().size());
        verify(store, never()).upload(anyString(), argThat(file -> file != null && file.getName().equals("manifest.json")));
        String checkpoint = new String(Files.readAllBytes(new File(context.getWorkDirectory(), "job.json").toPath()),
                StandardCharsets.UTF_8);
        assertFalse(checkpoint.contains("https://download.example.test"));
        assertEquals("public neutral", wire.contentContext().getCreator());
        assertEquals("fixture player", wire.getGamePlayerName());
        assertEquals("neutral", wire.getStreamerName());
    }
    @Test public void uposCredentialsStayOffDiskAndPendingDeliveryAvoidsDuplicateUpload() throws Exception {
        doAnswer(call -> {
            File file = call.getArgument(1);
            HighlightJob.Asset asset = new HighlightJob.Asset();
            asset.setFilename(file.getName());
            asset.setKey("upos/" + call.getArgument(0) + "/" + file.getName());
            asset.setBytes(1);
            asset.setSha256(call.getArgument(0));
            asset.setUposAuth("test-only-auth");
            asset.setDownloadUrl("https://upos-test.bilivideo.com/fixture");
            asset.setDownloadExpiresAt(Long.MAX_VALUE);
            return asset;
        }).when(store).upload(anyString(), any(File.class));
        doNothing().when(store).authorize(anyList());
        assertTrue(delivery.deliver(context, HighlightGame.LOL, timeline));
        ArgumentCaptor<HighlightJob> sent = ArgumentCaptor.forClass(HighlightJob.class);
        verify(queue).submit(sent.capture());
        assertEquals("test-only-auth", sent.getValue().assets().get(0).getUposAuth());
        String manifest = new String(Files.readAllBytes(context.getWorkDirectory().toPath().resolve("job.json")),
                StandardCharsets.UTF_8);
        assertFalse(manifest.contains("test-only-auth"));
        assertFalse(manifest.contains("bilivideo.com"));
        when(queue.pending(sent.getValue().getJobId())).thenReturn(true);
        assertTrue(delivery.deliver(context, HighlightGame.LOL, timeline));
        verify(store, times(2)).upload(anyString(), any(File.class));
        verify(queue, times(1)).submit(any());
        when(queue.pending(sent.getValue().getJobId())).thenReturn(false);
        assertTrue(delivery.deliver(context, HighlightGame.LOL, timeline));
        verify(store, times(2)).recoverVideo(anyString(), any(), any());
        verify(store, times(2)).upload(anyString(), any(File.class));
    }

    private HighlightJob.Candidate candidate(String id) {
        HighlightJob.Candidate candidate = new HighlightJob.Candidate();
        candidate.setCandidateId(id);
        candidate.setDuration(20);
        candidate.setReason("event");
        HighlightJob.SourceSlice slice = new HighlightJob.SourceSlice();
        slice.setSource("P01.mp4");
        slice.setSourceBytes(1);
        slice.setEnd(20);
        candidate.setSources(Collections.singletonList(slice));
        return candidate;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
