package com.sh.engine.processor.plugin;

import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.engine.delivery.DriverRecordingDelivery;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;

/** 仅配置弹幕合成时也交付整场，Driver 始终保留干净原片。 */
@Component
public class DanmakuMergePlugin implements VideoProcessPlugin {
    @Resource
    private DriverRecordingDelivery delivery;

    @Override
    public String getPluginName() { return ProcessPluginEnum.DAMAKU_MERGE.getType(); }

    @Override
    public boolean process(String recordPath) { return delivery.deliver(recordPath, null); }

    @Override
    public int getMaxProcessParallel() { return 1; }
}
