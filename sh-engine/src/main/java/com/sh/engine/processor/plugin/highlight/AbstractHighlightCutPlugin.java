package com.sh.engine.processor.plugin.highlight;

import com.sh.common.delivery.HighlightGame;
import com.sh.engine.delivery.DriverRecordingDelivery;
import com.sh.engine.processor.plugin.VideoProcessPlugin;
import javax.annotation.Resource;

/** 游戏插件只交付整场原片。 */
public abstract class AbstractHighlightCutPlugin implements VideoProcessPlugin {
    @Resource
    private DriverRecordingDelivery delivery;

    @Override
    public final boolean process(String recordPath) {
        return delivery.deliver(recordPath, game());
    }

    @Override
    public int getMaxProcessParallel() { return 1; }

    @Override
    public final String getPluginName() { return game().getPlugin(); }

    /** 游戏决定插件标识和默认成片布局。 */
    protected abstract HighlightGame game();
}
