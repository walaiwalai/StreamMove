package com.sh.engine.processor.plugin.highlight;
import com.sh.common.delivery.HighlightGame;
import com.sh.engine.constant.ProcessPluginEnum;
import org.junit.Test;
import static org.junit.Assert.*;

public class LoLVodHighlightCutPluginTest {
    @Test public void retainsTheExistingPluginIdentityAndDriverContract() {
        LoLVodHighlightCutPlugin plugin = new LoLVodHighlightCutPlugin();
        assertEquals(ProcessPluginEnum.LOL_HL_VOD_CUT.getType(), plugin.getPluginName());
        assertEquals(HighlightGame.LOL, plugin.game());
        assertEquals(1, plugin.getMaxProcessParallel());
    }
}
