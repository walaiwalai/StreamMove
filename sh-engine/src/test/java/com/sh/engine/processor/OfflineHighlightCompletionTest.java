package com.sh.engine.processor;

import com.sh.config.manager.*;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.*;
import com.sh.engine.processor.plugin.LoLVodHighLightCutPlugin;
import com.sh.engine.processor.plugin.highlight.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class OfflineHighlightCompletionTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Test public void workerRecoveryDoesNotRecallARecordingAlreadySkippedOffline() throws Exception {
        File directory = temp.newFolder();
        Files.write(new File(directory, "P01.mp4").toPath(), new byte[]{1});
        new FileStatusModel().writeSelfToFile(directory.toString());
        StreamerConfig config = StreamerConfig.builder().name("neutral")
                .videoPlugins(Collections.singletonList(HighlightGame.LOL.getPlugin())).build();
        Field configs = ConfigFetcher.class.getDeclaredField("name2StreamerMap");
        configs.setAccessible(true); Object previous = configs.get(null);
        LoLVodHighLightCutPlugin plugin = new LoLVodHighLightCutPlugin();
        DriverHighlightDelivery delivery = mock(DriverHighlightDelivery.class);
        when(delivery.deliver(any(), any(), any())).thenReturn(true, false);
        set(AbstractHighlightCutPlugin.class, plugin, "delivery", delivery);
        WorkProcessStageProcessor processor = new WorkProcessStageProcessor();
        set(WorkProcessStageProcessor.class, processor, "videoProcessPlugins", Collections.singletonList(plugin));
        StatusManager statuses = mock(StatusManager.class);
        when(statuses.tryStartPostProcess(anyString(), anyString())).thenReturn(true);
        set(WorkProcessStageProcessor.class, processor, "statusManager", statuses);
        Method init = WorkProcessStageProcessor.class.getDeclaredMethod("init");
        init.setAccessible(true); init.invoke(processor);
        Streamer streamer = new Streamer(); streamer.setName("neutral");
        streamer.setRecordPaths(Collections.singletonList(directory.toString()));
        try {
            configs.set(null, Collections.singletonMap("neutral", config));
            StreamerInfoHolder.addStreamer(streamer);
            RecordContext context = new RecordContext();
            processor.processInternal(context);
            assertTrue(FileStatusModel.loadFromFile(directory.toString()).isFinishedPlugin(HighlightGame.LOL.getPlugin()));
            processor.processInternal(context);
            verify(delivery, times(1)).deliver(any(), any(), any());
            assertEquals(1, context.getProcessedRecordFiles().size());
        } finally { configs.set(null, previous); StreamerInfoHolder.clear(); }
    }
    private void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }
}
