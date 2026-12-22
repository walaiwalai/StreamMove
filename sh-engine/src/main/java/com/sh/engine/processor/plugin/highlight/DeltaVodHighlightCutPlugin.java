package com.sh.engine.processor.plugin.highlight;

import com.sh.common.delivery.HighlightGame;
import org.springframework.stereotype.Component;

@Component
public class DeltaVodHighlightCutPlugin extends AbstractHighlightCutPlugin {
    @Override
    protected HighlightGame game() { return HighlightGame.DELTA; }
}
