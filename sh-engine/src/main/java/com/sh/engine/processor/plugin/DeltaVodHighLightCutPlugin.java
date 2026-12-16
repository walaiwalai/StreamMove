package com.sh.engine.processor.plugin;

import com.sh.config.configuration.DriverMode;
import com.sh.engine.constant.*;
import com.sh.engine.processor.plugin.highlight.*;
import org.springframework.stereotype.Component;

/** 三角洲使用独立 HUD 提示规则召回，不把提示直接认定为精彩。 */
@Component
@DriverMode
public class DeltaVodHighLightCutPlugin extends AbstractHighlightCutPlugin {
    @Override
    protected HighlightGame game() { return HighlightGame.DELTA; }
}
