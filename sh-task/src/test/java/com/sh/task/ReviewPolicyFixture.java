package com.sh.task;

import com.sh.common.delivery.HighlightReviewPolicy;

/** 模拟已交付的精审快照，测试不依赖 Driver 当前的配置策略。 */
public final class ReviewPolicyFixture {
    private ReviewPolicyFixture() {
    }

    /** 每次返回独立快照，供用例调整单项限制。 */
    public static HighlightReviewPolicy policy() {
        HighlightReviewPolicy policy = new HighlightReviewPolicy();
        policy.setMaxClips(5);
        policy.setMaxTotalSeconds(300);
        policy.setMinClipSeconds(1);
        policy.setMaxClipSeconds(120);
        policy.setMinScore(7);
        return policy;
    }
}
