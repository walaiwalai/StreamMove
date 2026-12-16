package com.sh.engine.constant;

import com.sh.engine.model.highlight.core.HighlightOutputMode;

/** 游戏任务的固定协议标识，不通过昵称推断游戏。 */
public enum HighlightGame {
    LOL(ProcessPluginEnum.LOL_HL_VOD_CUT, HighlightOutputMode.MERGED_VERTICAL_WITH_COVER, "英雄联盟"),
    VALORANT(ProcessPluginEnum.VALORANT_HL_VOD_CUT, HighlightOutputMode.MERGED_WITH_COVER, "无畏契约"),
    DELTA(ProcessPluginEnum.DELTA_HL_VOD_CUT, HighlightOutputMode.MERGED_WITH_COVER, "三角洲行动"),
    ;

    private final ProcessPluginEnum plugin;
    private final HighlightOutputMode outputMode;
    private final String displayName;

    HighlightGame(ProcessPluginEnum plugin, HighlightOutputMode outputMode, String displayName) {
        this.plugin = plugin;
        this.outputMode = outputMode;
        this.displayName = displayName;
    }
    public String getPlugin() { return plugin.getType(); }
    public HighlightOutputMode getOutputMode() { return outputMode; }
    public String getDisplayName() { return displayName; }
}
