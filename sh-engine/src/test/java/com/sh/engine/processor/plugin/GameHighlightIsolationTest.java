package com.sh.engine.processor.plugin;

import com.sh.engine.processor.plugin.highlight.*;
import com.sh.config.exception.*;
import com.sh.config.model.config.StreamerConfig;
import com.sh.engine.constant.ProcessPluginEnum;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.*;
import org.mockito.ArgumentCaptor;
import com.sh.engine.model.highlight.core.HighlightProcessContext;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class GameHighlightIsolationTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void dependencyFailureIsRetryableAndPreservesTheSource() throws Exception {
        LoLVodHighLightCutPlugin plugin = new LoLVodHighLightCutPlugin();
        DriverHighlightDelivery delivery = mock(DriverHighlightDelivery.class);
        when(delivery.deliver(any(), any(), any())).thenThrow(new IOException("OCR unavailable"));
        inject(AbstractHighlightCutPlugin.class, plugin, "delivery", delivery);
        File path = temporary.newFolder();
        File source = new File(path, "P01.mp4");
        Files.write(source.toPath(), new byte[]{1});
        try { plugin.process(path.toString()); fail("dependency failure was swallowed"); }
        catch (StreamerRecordException error) { assertEquals(ErrorEnum.PROCESS_LATER, error.getErrorEnum()); }
        assertTrue(source.isFile());
    }

    @Test public void candidateInputExcludesAnOldHighlightFile() throws Exception {
        File path = temporary.newFolder();
        File source = new File(path, "ordinary-name.mp4");
        Files.write(source.toPath(), new byte[]{1});
        Files.write(new File(path, "highlight.mp4").toPath(), new byte[]{2});
        LoLVodHighLightCutPlugin plugin = new LoLVodHighLightCutPlugin();
        DriverHighlightDelivery delivery = mock(DriverHighlightDelivery.class);
        inject(AbstractHighlightCutPlugin.class, plugin, "delivery", delivery);
        when(delivery.deliver(any(), any(), any())).thenReturn(true);
        assertTrue(plugin.process(path.toString()));
        ArgumentCaptor<HighlightProcessContext> context = ArgumentCaptor.forClass(HighlightProcessContext.class);
        verify(delivery).deliver(context.capture(), any(), any());
        assertEquals(Collections.singletonList(source), context.getValue().getSourceVideos());
    }

    @Test public void readinessFailureUsesTheExistingRetryContract() throws Exception {
        LoLVodHighLightCutPlugin plugin = new LoLVodHighLightCutPlugin();
        DriverHighlightDelivery delivery = mock(DriverHighlightDelivery.class);
        IllegalArgumentException failure = new IllegalArgumentException("Invalid publication configuration");
        when(delivery.deliver(any(), any(), any())).thenThrow(failure);
        inject(AbstractHighlightCutPlugin.class, plugin, "delivery", delivery);
        File path = temporary.newFolder();
        Files.write(new File(path, "P01.mp4").toPath(), new byte[]{1});
        try { plugin.process(path.toString()); fail("readiness failure was swallowed"); }
        catch (StreamerRecordException error) {
            assertEquals(ErrorEnum.PROCESS_LATER, error.getErrorEnum());
            assertSame(failure, error.getCause());
        }
    }

    @Test public void sourceDiscoveryFailureUsesTheExistingRetryContract() throws Exception {
        File missing = new File(temporary.newFolder(), "missing");
        try { new LoLVodHighLightCutPlugin().process(missing.toString()); fail("discovery failure was swallowed"); }
        catch (StreamerRecordException error) {
            assertEquals(ErrorEnum.PROCESS_LATER, error.getErrorEnum());
            assertNotNull(error.getCause());
        }
    }

    private void inject(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test public void legacyCutIsOnlyEnabledWithoutAGameTask() {
        String legacy = ProcessPluginEnum.DAN_MU_HL_VOD_CUT.getType();
        StreamerConfig config = StreamerConfig.builder().name("test").build();
        config.setVideoPlugins(Collections.singletonList(legacy));
        assertTrue(ProcessPluginEnum.getAllPlugins(config).contains(legacy));
        for (ProcessPluginEnum game : Arrays.asList(ProcessPluginEnum.LOL_HL_VOD_CUT,
                ProcessPluginEnum.VALORANT_HL_VOD_CUT, ProcessPluginEnum.DELTA_HL_VOD_CUT)) {
            config.setVideoPlugins(Arrays.asList(legacy, game.getType()));
            List<String> configured = ProcessPluginEnum.getAllPlugins(config);
            assertTrue(configured.contains(game.getType()));
            assertFalse(configured.contains(legacy));
        }
    }
}
