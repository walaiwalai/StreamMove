package com.sh.engine.model.highlight.core;

import com.sh.engine.constant.HighlightGame;
import lombok.Getter;
import java.util.Objects;

/** 一次剪辑共享的公开主体与游戏；内部任务标识不作为展示名猜测规则。 */
@Getter
public final class HighlightContentContext {
    private final HighlightGame game;
    private final String creator;

    /** 公开名称由 driver 快照提供；没有另外配置时沿用原主播名。 */
    public HighlightContentContext(HighlightGame game, String creator) {
        this.game = Objects.requireNonNull(game, "Missing highlight game");
        if (creator == null || creator.trim().isEmpty() || creator.matches("(?s).*\\p{Cntrl}.*")) {
            throw new IllegalArgumentException("Invalid highlight creator identity");
        }
        this.creator = creator.trim();
    }

    /** 生成与恢复标题时使用相同的游戏和主播前缀。 */
    public String titlePrefix() {
        return game.getDisplayName() + "｜" + creator + "｜";
    }

    /** 主体前缀由程序固定，模型只撰写操作正文，不能省略或改写主播身份。 */
    public String title(String body) {
        if (body == null || body.trim().isEmpty()) { throw new IllegalArgumentException("Missing highlight title body"); }
        return titlePrefix() + body.trim();
    }
}
