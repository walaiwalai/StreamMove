package com.sh.engine.processor.plugin;

import com.sh.engine.processor.plugin.highlight.AbstractHighlightCutPlugin;
import org.springframework.stereotype.Component;
import com.sh.config.configuration.DriverMode;
import com.sh.engine.constant.HighlightGame;

/**
 * 无畏契约录像使用专属识别规则召回候选。
 */
@Component
@DriverMode
public class ValorantVodHighLightCutPlugin extends AbstractHighlightCutPlugin {
    @Override
    protected HighlightGame game() { return HighlightGame.VALORANT; }
}
