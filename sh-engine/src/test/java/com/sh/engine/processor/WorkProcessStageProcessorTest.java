package com.sh.engine.processor;

import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.StatusManager;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.engine.constant.RecordTaskStateEnum;
import com.sh.engine.model.RecordContext;
import com.sh.engine.model.Streamer;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.processor.plugin.TsToMP4TransferPlugin;
import com.sh.engine.processor.plugin.VideoMetaDetectPlugin;
import com.sh.engine.service.VideoMergeService;
import com.sh.engine.service.impl.VideoMergeServiceImpl;
import com.sh.message.service.MsgSendService;
import com.sh.engine.processor.plugin.VideoProcessPlugin;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Arrays;
import java.util.List;
import java.util.ArrayList;
import java.nio.file.Files;
import java.util.stream.Collectors;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class WorkProcessStageProcessorTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void ordinaryRecordingDoesNotUploadAStaleHighlight() throws Exception {
        assertDeliveredFiles(Collections.emptyList(), Collections.emptyList(),
                Arrays.asList("P10.mp4", "P02.mp4", "ordinary.mp4", "highlight.mp4", "danmaku.txt"),
                Arrays.asList("P02.mp4", "P10.mp4", "ordinary.mp4"));
    }

    @Test public void legacyDanmakuOutputIsDeliveredAlongsideTheRecording() throws Exception {
        assertDeliveredFiles(Collections.singletonList(ProcessPluginEnum.DAN_MU_HL_VOD_CUT), Collections.emptyList(),
                Arrays.asList("P01.mp4", "highlight.mp4"), Arrays.asList("P01.mp4", "highlight.mp4"));
    }

    @Test public void gamePluginDisablesLegacyGenerationAndExcludesStaleHighlights() throws Exception {
        assertDeliveredFiles(Arrays.asList(ProcessPluginEnum.DAN_MU_HL_VOD_CUT, ProcessPluginEnum.LOL_HL_VOD_CUT),
                Collections.emptyList(), Arrays.asList("P01.mp4", "highlight.mp4"),
                Collections.singletonList("P01.mp4"));
    }

    @Test public void completedPluginsRestoreDeliveryWithoutRunningAgain() throws Exception {
        assertDeliveredFiles(Collections.singletonList(ProcessPluginEnum.DAN_MU_HL_VOD_CUT),
                Collections.singletonList(ProcessPluginEnum.DAN_MU_HL_VOD_CUT.getType()),
                Arrays.asList("P01.mp4", "highlight.mp4"), Arrays.asList("P01.mp4", "highlight.mp4"));
    }

    @Test public void failedTransferKeepsSourceAndDefersRecording() throws Exception {
        File source = temporary.newFile("P01.ts");
        TsToMP4TransferPlugin plugin = new TsToMP4TransferPlugin();
        setField(plugin, "videoMergeService", mock(VideoMergeService.class));
        setField(plugin, "msgSendService", mock(MsgSendService.class));
        assertFalse(plugin.process(temporary.getRoot().toString()));
        assertTrue(source.isFile());
    }

    @Test public void tsTransferPublishesOnlyCompletedMediaWithLiteralPath() throws Exception {
        File source = new File(temporary.getRoot(), "P01 $HOME.ts");
        File target = new File(temporary.getRoot(), "P01 $HOME.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=c=blue:s=160x90:r=10:d=2", "-c:v", "libx264", source.toString());
        VideoMergeService service = new VideoMergeServiceImpl();
        assertTrue(service.ts2Mp4(source));
        assertEquals(2, MediaCmd.duration(target), .05);
        File broken = temporary.newFile("P02.ts");
        try { assertFalse(service.ts2Mp4(broken)); }
        catch (StreamerRecordException expected) { assertEquals(ErrorEnum.CMD_EXIT_CODE_UN_NORMAL, expected.getErrorEnum()); }
        assertTrue(broken.exists());
        assertEquals(3, temporary.getRoot().list().length);
    }

    @Test public void recordingProbeUsesLiteralPathsAndOrdersSegments() throws Exception {
        File directory = temporary.newFolder("2026-01-01-12-00-00");
        new FileStatusModel().writeSelfToFile(directory.toString());
        for (String name : Arrays.asList("P02.mp4", "P01 $HOME.mp4")) {
            MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    "color=c=blue:s=160x90:r=10:d=2", "-c:v", "libx264", new File(directory, name).toString());
        }
        assertTrue(new VideoMetaDetectPlugin().process(directory.toString()));
        FileStatusModel status = FileStatusModel.loadFromFile(directory.toString());
        FileStatusModel.VideoMetaInfo first = status.getMetaMap().get("P01 $HOME.mp4");
        assertEquals(160, first.getWidth());
        assertEquals(2, first.getDurationSecond());
        assertEquals(first.getRecordEndTimeStamp(), status.getMetaMap().get("P02.mp4").getRecordStartTimeStamp());
    }

    @Test public void interruptedProbeNeverDeletesRecordedSegments() throws Exception {
        File directory = temporary.newFolder("2026-01-01-12-00-00");
        new FileStatusModel().writeSelfToFile(directory.toString());
        File first = new File(directory, "P01.mp4");
        File second = new File(directory, "P02.mp4");
        Files.write(first.toPath(), new byte[]{1});
        Files.write(second.toPath(), new byte[]{2});
        Thread.currentThread().interrupt();
        try {
            new VideoMetaDetectPlugin().process(directory.toString());
            fail("Interrupted probe accepted");
        } catch (StreamerRecordException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            assertTrue(first.isFile());
            assertTrue(second.isFile());
        }
    }

    @Test public void deferredRecordingDoesNotBlockReadyRecording() throws Exception {
        File deferred = temporary.newFolder();
        File ready = temporary.newFolder();
        String name = ProcessPluginEnum.LOL_HL_VOD_CUT.getType();
        new FileStatusModel().writeSelfToFile(deferred.toString());
        FileStatusModel done = new FileStatusModel();
        done.finishPlugin(name);
        done.writeSelfToFile(ready.toString());
        Files.write(new File(ready, "P01.mp4").toPath(), new byte[]{1});
        VideoProcessPlugin plugin = mock(VideoProcessPlugin.class);
        when(plugin.getPluginName()).thenReturn(name);
        when(plugin.getMaxProcessParallel()).thenReturn(1);
        when(plugin.process(deferred.toString())).thenThrow(new StreamerRecordException(ErrorEnum.PROCESS_LATER));
        WorkProcessStageProcessor processor = new WorkProcessStageProcessor();
        setField(processor, "videoProcessPlugins", Collections.singletonList(plugin));
        setField(processor, "statusManager", new StatusManager());
        Method init = WorkProcessStageProcessor.class.getDeclaredMethod("init");
        init.setAccessible(true);
        init.invoke(processor);
        Streamer streamer = new Streamer();
        streamer.setName("test");
        streamer.setRecordPaths(Arrays.asList(deferred.toString(), ready.toString()));
        Object previous = getField(ConfigFetcher.class, "name2StreamerMap");
        try {
            StreamerConfig config = StreamerConfig.builder().name("test").videoPlugins(Collections.singletonList(name)).build();
            setField(ConfigFetcher.class, "name2StreamerMap", Collections.singletonMap("test", config));
            StreamerInfoHolder.addStreamer(streamer);
            RecordContext context = RecordContext.builder().state(RecordTaskStateEnum.STREAM_RECORD_FINISH).build();
            processor.process(context);
            assertEquals(Collections.singleton(ready.toString()), context.getProcessedRecordFiles().keySet());
            assertFalse(FileStatusModel.loadFromFile(deferred.toString()).isFinishedPlugin(name));
        } finally {
            StreamerInfoHolder.clear();
            setField(ConfigFetcher.class, "name2StreamerMap", previous);
        }
    }

    @Test public void unreadableProgressDoesNotBlockAnotherRecordingOrResetProgress() throws Exception {
        File broken = temporary.newFolder();
        File ready = temporary.newFolder();
        File progress = new File(broken, "fileStatus.json");
        byte[] truncated = "{\"finishedPlatforms\":[".getBytes(StandardCharsets.UTF_8);
        Files.write(progress.toPath(), truncated);
        new FileStatusModel().writeSelfToFile(ready.toString());
        File video = new File(ready, "P01.mp4");
        Files.write(video.toPath(), new byte[]{1});
        WorkProcessStageProcessor processor = new WorkProcessStageProcessor();
        setField(processor, "statusManager", new StatusManager());
        Streamer streamer = new Streamer();
        streamer.setName("test");
        streamer.setRecordPaths(Arrays.asList(broken.toString(), ready.toString()));
        Object previous = getField(ConfigFetcher.class, "name2StreamerMap");
        try {
            setField(ConfigFetcher.class, "name2StreamerMap", Collections.singletonMap("test",
                    StreamerConfig.builder().name("test").build()));
            StreamerInfoHolder.addStreamer(streamer);
            RecordContext context = new RecordContext();
            processor.processInternal(context);
            assertEquals(Collections.singletonMap(ready.toString(), Collections.singletonList(video)),
                    context.getProcessedRecordFiles());
            assertArrayEquals(truncated, Files.readAllBytes(progress.toPath()));
        } finally {
            StreamerInfoHolder.clear();
            setField(ConfigFetcher.class, "name2StreamerMap", previous);
        }
    }

    @Test public void noMediaDoesNotProduceAnUploadDirectory() throws Exception {
        assertDeliveredFiles(Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList("danmaku.txt"), Collections.emptyList());
    }

    @Test public void emptySegmentPreventsPartialRecordingDelivery() throws Exception {
        assertDeliveredFiles(Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList("P01.mp4"), Collections.emptyList(), "P02.mp4");
    }

    @Test public void audioRecordingRemainsDeliverable() throws Exception {
        assertDeliveredFiles(Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList("P01.m4a"), Collections.singletonList("P01.m4a"));
    }

    @Test public void lostCompletionStateCannotBeSwallowedAsAnOptionalPluginFailure() throws Exception {
        File directory = temporary.newFolder();
        Files.write(new File(directory, "P01.mp4").toPath(), new byte[]{1});
        new FileStatusModel().writeSelfToFile(directory.toString());
        VideoProcessPlugin plugin = mock(VideoProcessPlugin.class);
        when(plugin.getPluginName()).thenReturn(ProcessPluginEnum.DAMAKU_MERGE.getType());
        when(plugin.getMaxProcessParallel()).thenReturn(1);
        when(plugin.process(directory.toString())).thenAnswer(call -> {
            Files.delete(new File(directory, "fileStatus.json").toPath());
            return true;
        });
        WorkProcessStageProcessor processor = new WorkProcessStageProcessor();
        setField(processor, "videoProcessPlugins", Collections.singletonList(plugin));
        StatusManager statuses = new StatusManager();
        setField(processor, "statusManager", statuses);
        Method init = WorkProcessStageProcessor.class.getDeclaredMethod("init");
        init.setAccessible(true); init.invoke(processor);
        Streamer streamer = new Streamer(); streamer.setName("test");
        streamer.setRecordPaths(Collections.singletonList(directory.toString()));
        StreamerConfig config = StreamerConfig.builder().name("test")
                .videoPlugins(Collections.singletonList(plugin.getPluginName())).build();
        Object previous = getField(ConfigFetcher.class, "name2StreamerMap");
        RecordContext context = RecordContext.builder().state(RecordTaskStateEnum.STREAM_RECORD_FINISH).build();
        try {
            setField(ConfigFetcher.class, "name2StreamerMap", Collections.singletonMap("test", config));
            StreamerInfoHolder.addStreamer(streamer);
            try { processor.process(context); fail("missing progress was treated as an optional failure"); }
            catch (StreamerRecordException error) { assertEquals(ErrorEnum.PROCESS_LATER, error.getErrorEnum()); }
            assertEquals(RecordTaskStateEnum.STREAM_RECORD_FINISH, context.getState());
            assertTrue(context.getProcessedRecordFiles().isEmpty());
            assertFalse(statuses.isPathOccupied(directory.toString(), "test"));
            assertTrue(new File(directory, "P01.mp4").isFile());
        } finally { StreamerInfoHolder.clear(); setField(ConfigFetcher.class, "name2StreamerMap", previous); }
    }

    private void assertDeliveredFiles(List<ProcessPluginEnum> selected, List<String> finished,
                                      List<String> filenames, List<String> expected, String... emptyFiles) throws Exception {
        File directory = temporary.newFolder();
        for (String filename : filenames) { Files.write(new File(directory, filename).toPath(), new byte[]{1}); }
        for (String filename : emptyFiles) { Files.createFile(new File(directory, filename).toPath()); }
        FileStatusModel status = new FileStatusModel();
        for (String name : finished) { status.finishPlugin(name); }
        status.writeSelfToFile(directory.toString());
        StreamerConfig config = StreamerConfig.builder().name("test")
                .videoPlugins(selected.stream().map(ProcessPluginEnum::getType).collect(Collectors.toList())).build();
        List<VideoProcessPlugin> plugins = new ArrayList<>();
        for (ProcessPluginEnum type : selected) {
            VideoProcessPlugin plugin = mock(VideoProcessPlugin.class);
            when(plugin.getPluginName()).thenReturn(type.getType());
            when(plugin.getMaxProcessParallel()).thenReturn(1);
            when(plugin.process(directory.toString())).thenReturn(true);
            plugins.add(plugin);
        }
        WorkProcessStageProcessor processor = new WorkProcessStageProcessor();
        setField(processor, "videoProcessPlugins", plugins);
        setField(processor, "statusManager", new StatusManager());
        Method init = WorkProcessStageProcessor.class.getDeclaredMethod("init");
        init.setAccessible(true); init.invoke(processor);
        Streamer streamer = new Streamer(); streamer.setName("test");
        streamer.setRecordPaths(Collections.singletonList(directory.toString()));
        Object previous = getField(ConfigFetcher.class, "name2StreamerMap");
        try {
            setField(ConfigFetcher.class, "name2StreamerMap", Collections.singletonMap("test", config));
            StreamerInfoHolder.addStreamer(streamer);
            RecordContext context = new RecordContext();
            processor.processInternal(context);
            List<File> actual = context.getProcessedRecordFiles().getOrDefault(directory.toString(), Collections.emptyList());
            assertEquals(expected, actual.stream().map(File::getName).collect(Collectors.toList()));
            for (VideoProcessPlugin plugin : plugins) {
                boolean disabledLegacy = selected.size() > 1 && ProcessPluginEnum.DAN_MU_HL_VOD_CUT.getType().equals(plugin.getPluginName());
                verify(plugin, times(disabledLegacy || finished.contains(plugin.getPluginName()) ? 0 : 1)).process(directory.toString());
            }
        } finally { StreamerInfoHolder.clear(); setField(ConfigFetcher.class, "name2StreamerMap", previous); }
    }

    @Test public void failedHighlightDoesNotAdvanceStageOrMarkPluginFinished() throws Exception {
        assertFailurePolicy(ProcessPluginEnum.VALORANT_HL_VOD_CUT, null, true);
    }

    @Test public void highlightFailureContractAlsoAppliesToOtherGames() throws Exception {
        assertFailurePolicy(ProcessPluginEnum.LOL_HL_VOD_CUT, null, true);
    }

    @Test public void ordinaryPluginReturningUnfinishedUsesTheSameRetryContract() throws Exception {
        assertFailurePolicy(ProcessPluginEnum.DAMAKU_MERGE, null, true);
    }

    @Test public void optionalPluginExceptionsKeepTheExistingContinuePolicy() throws Exception {
        assertFailurePolicy(ProcessPluginEnum.DAMAKU_MERGE, new IllegalStateException("merge failed"), false);
        assertFailurePolicy(ProcessPluginEnum.DAMAKU_MERGE,
                new StreamerRecordException(ErrorEnum.HIGHLIGHT_ANALYSIS_ERROR), false);
    }

    @Test public void systemPluginExceptionStillBlocksTheNextStage() throws Exception {
        assertFailurePolicy(ProcessPluginEnum.TS_2_MP4_TRANSFER, new IllegalStateException("transfer failed"), true);
    }

    @Test public void highlightExceptionsSkipTheCurrentRoundWithoutChangingOtherPlugins() throws Exception {
        assertFailurePolicy(ProcessPluginEnum.LOL_HL_VOD_CUT,
                new StreamerRecordException(ErrorEnum.HIGHLIGHT_ANALYSIS_ERROR), false);
        assertFailurePolicy(ProcessPluginEnum.VALORANT_HL_VOD_CUT,
                new StreamerRecordException(ErrorEnum.PROCESS_PLUGIN_FAILED), false);
    }

    private void assertFailurePolicy(ProcessPluginEnum pluginType, RuntimeException failure, boolean retryable) throws Exception {
        File directory = temporary.newFolder();
        new FileStatusModel().writeSelfToFile(directory.getAbsolutePath());
        Streamer streamer = new Streamer(); streamer.setName("test");
        streamer.setRecordPaths(Collections.singletonList(directory.getAbsolutePath()));
        Object previous = getField(ConfigFetcher.class, "name2StreamerMap");
        String name = pluginType.getType();
        StreamerConfig config = StreamerConfig.builder().name("test").videoPlugins(Collections.singletonList(name)).build();
        setField(ConfigFetcher.class, "name2StreamerMap", Collections.singletonMap("test", config));
        VideoProcessPlugin plugin = mock(VideoProcessPlugin.class);
        when(plugin.getPluginName()).thenReturn(name); when(plugin.getMaxProcessParallel()).thenReturn(1);
        if (failure == null) { when(plugin.process(directory.getAbsolutePath())).thenReturn(false); }
        else { when(plugin.process(directory.getAbsolutePath())).thenThrow(failure); }
        WorkProcessStageProcessor processor = new WorkProcessStageProcessor();
        StatusManager status = new StatusManager();
        setField(processor, "videoProcessPlugins", Collections.singletonList(plugin));
        setField(processor, "statusManager", status);
        Method init = WorkProcessStageProcessor.class.getDeclaredMethod("init");
        init.setAccessible(true); init.invoke(processor);
        RecordContext context = RecordContext.builder().state(RecordTaskStateEnum.STREAM_RECORD_FINISH).build();
        StreamerInfoHolder.addStreamer(streamer);
        try {
            if (retryable) {
                try { processor.process(context); fail("failure was swallowed"); }
                catch (RuntimeException expected) { assertEquals(RecordTaskStateEnum.STREAM_RECORD_FINISH, context.getState()); }
            } else {
                processor.process(context);
                assertEquals(RecordTaskStateEnum.VIDEO_PROCESS_FINISH, context.getState());
            }
            assertFalse(FileStatusModel.loadFromFile(directory.getAbsolutePath()).isFinishedPlugin(name));
            assertFalse(status.isPathOccupied(directory.getAbsolutePath(), "test"));
            doReturn(true).when(plugin).process(directory.getAbsolutePath());
            context.setState(RecordTaskStateEnum.STREAM_RECORD_FINISH);
            processor.process(context);
            assertEquals(RecordTaskStateEnum.VIDEO_PROCESS_FINISH, context.getState());
            assertTrue(FileStatusModel.loadFromFile(directory.getAbsolutePath()).isFinishedPlugin(name));
        } finally {
            StreamerInfoHolder.clear();
            setField(ConfigFetcher.class, "name2StreamerMap", previous);
        }
    }

    @Test public void existingOccupationCannotBeOverwrittenBySecondEntry() {
        StatusManager status = new StatusManager();
        String path = "/test/" + System.nanoTime();
        try {
            assertTrue(status.tryStartPostProcess(path, "first"));
            assertFalse(status.tryStartPostProcess(path, "second"));
            assertEquals("first", status.getCurPostProcessType(path));
        } finally { status.finishPostProcess(path); }
    }
    private static Object getField(Object target, String name) throws Exception {
        Field field = (target instanceof Class ? (Class<?>) target : target.getClass()).getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target instanceof Class ? null : target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = (target instanceof Class ? (Class<?>) target : target.getClass()).getDeclaredField(name);
        field.setAccessible(true);
        field.set(target instanceof Class ? null : target, value);
    }

}
