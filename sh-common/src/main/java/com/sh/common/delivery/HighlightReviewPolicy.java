package com.sh.common.delivery;

import lombok.Data;

/** driver 随任务传递的精审预算；三种游戏不隐式共用最终成片长度。 */
@Data
public class HighlightReviewPolicy {
    private int maxClips;
    private int maxTotalSeconds;
    private int minClipSeconds;
    private int maxClipSeconds;
    private int minScore;

    /** 所有时长、数量和评分都必须在接收任务时校验。 */
    public void validate() {
        if (maxClips <= 0 || maxClips > 20 || minClipSeconds <= 0 || maxClipSeconds < minClipSeconds
                || maxClipSeconds > 300 || maxTotalSeconds < minClipSeconds || maxTotalSeconds > 3600
                || minScore < 0 || minScore > 10) {
            throw new IllegalArgumentException("Invalid highlight review policy");
        }
    }
}
