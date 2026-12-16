package com.sh.engine.processor.plugin;
import com.sh.engine.constant.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class LoLVodHighLightCutPluginTest {
    @Test public void retainsTheExistingPluginIdentityAndDriverContract() {
        LoLVodHighLightCutPlugin plugin = new LoLVodHighLightCutPlugin();
        assertEquals(ProcessPluginEnum.LOL_HL_VOD_CUT.getType(), plugin.getPluginName());
        assertEquals(HighlightGame.LOL, plugin.game());
        assertEquals(1, plugin.getMaxProcessParallel());
    }
}
