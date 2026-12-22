package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.delivery.DriverRecordingDelivery;
import com.sh.config.model.config.StreamerConfig;
import com.sh.engine.constant.ProcessPluginEnum;
import org.junit.*;
import java.lang.reflect.Field;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class GameHighlightIsolationTest {
    @Test public void gamePluginsOnlyHandOffTheRecordingPathAndGame() throws Exception {
        DriverRecordingDelivery delivery = mock(DriverRecordingDelivery.class);
        Field field = AbstractHighlightCutPlugin.class.getDeclaredField("delivery");
        field.setAccessible(true);
        for (AbstractHighlightCutPlugin plugin : Arrays.asList(new LoLVodHighlightCutPlugin(),
                new DeltaVodHighlightCutPlugin(), new ValorantVodHighlightCutPlugin())) {
            field.set(plugin, delivery);
            String path = plugin.getPluginName();
            when(delivery.deliver(eq(path), any())).thenReturn(true, false);
            assertTrue(plugin.process(path));
            assertFalse(plugin.process(path));
            verify(delivery, times(2)).deliver(eq(path), argThat(game -> game.getPlugin().equals(path)));
        }
    }

    @Test public void removedPluginIsIgnoredAloneOrAlongsideActivePlugins() {
        String removed = "DAN_MU_HL_VOD_CUT";
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        List<String> defaults = ProcessPluginEnum.getAllPlugins(config);
        config.setVideoPlugins(Collections.singletonList(removed));
        assertEquals(defaults, ProcessPluginEnum.getAllPlugins(config));
        for (ProcessPluginEnum plugin : Arrays.asList(ProcessPluginEnum.LOL_HL_VOD_CUT,
                ProcessPluginEnum.VALORANT_HL_VOD_CUT, ProcessPluginEnum.DELTA_HL_VOD_CUT, ProcessPluginEnum.DAMAKU_MERGE)) {
            config.setVideoPlugins(Arrays.asList(removed, plugin.getType()));
            List<String> configured = ProcessPluginEnum.getAllPlugins(config);
            assertTrue(configured.contains(plugin.getType()));
            assertFalse(configured.contains(removed));
        }
    }
}
