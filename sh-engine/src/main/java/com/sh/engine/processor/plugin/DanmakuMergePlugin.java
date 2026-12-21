package com.sh.engine.processor.plugin;

import com.sh.config.configuration.DriverMode;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.engine.processor.plugin.highlight.DriverHighlightDelivery;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;

/** 仅配置弹幕合成时也交付整场，Driver 始终保留干净原片。 */
@Component
@DriverMode
public class DanmakuMergePlugin implements VideoProcessPlugin {
    @Resource private DriverHighlightDelivery delivery;

    @Override
    public String getPluginName() { return ProcessPluginEnum.DAMAKU_MERGE.getType(); }

    @Override
    public boolean process(String recordPath) { return delivery.deliver(recordPath, null); }

    @Override
    public int getMaxProcessParallel() { return 1; }
}
