package com.sh.common.delivery;

/** 精彩剪辑的游戏和插件标识，不通过昵称推断游戏。 */
public enum HighlightGame {
    LOL("LOL_HL_VOD_CUT_V2", "英雄联盟"),
    VALORANT("VALORANT_HL_VOD_CUT", "无畏契约"),
    DELTA("DELTA_HL_VOD_CUT", "三角洲行动"),
    ;

    private final String plugin;
    private final String displayName;

    HighlightGame(String plugin, String displayName) {
        this.plugin = plugin;
        this.displayName = displayName;
    }
    public String getPlugin() { return plugin; }
    public String getDisplayName() { return displayName; }
}
