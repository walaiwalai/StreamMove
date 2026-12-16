package com.sh.engine.model.highlight.core;

import com.sh.engine.constant.HighlightGame;
import lombok.Data;

/** driver 随任务传递的精审预算；三种游戏不隐式共用最终成片长度。 */
@Data
public class HighlightReviewPolicy {
    private static final int MIN_CLIP_SECONDS = 1;
    private int maxClips;
    private int maxTotalSeconds;
    private int minClipSeconds;
    private int maxClipSeconds;
    private int minScore;

    /** 当前游戏策略的默认快照，后续变更不影响已经交付的任务。 */
    public static HighlightReviewPolicy forGame(HighlightGame game) {
        HighlightReviewPolicy policy = new HighlightReviewPolicy();
        policy.maxClips = game == HighlightGame.LOL ? 8 : 6;
        policy.maxTotalSeconds = game == HighlightGame.LOL ? 600 : 360;
        policy.minClipSeconds = MIN_CLIP_SECONDS;
        policy.maxClipSeconds = game == HighlightGame.LOL ? 120 : 90;
        policy.minScore = 7;
        return policy;
    }

    /** 所有时长、数量和评分都必须在接收任务时校验。 */
    public void validate() {
        if (maxClips <= 0 || maxClips > 20 || minClipSeconds <= 0 || maxClipSeconds < minClipSeconds
                || maxClipSeconds > 300 || maxTotalSeconds < minClipSeconds || maxTotalSeconds > 3600
                || minScore < 0 || minScore > 10) {
            throw new IllegalArgumentException("Invalid highlight review policy");
        }
    }
}
