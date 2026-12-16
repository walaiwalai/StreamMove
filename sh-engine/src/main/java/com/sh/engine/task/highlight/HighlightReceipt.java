package com.sh.engine.task.highlight;

import lombok.Data;

/** 发布回执协议；不更新数据库流量，也不驱动云端原片清理。 */
@Data
public class HighlightReceipt {
    public enum Outcome { PUBLISHED, DELIVERED, HEADLINE_REJECTED, NO_HIGHLIGHT, INPUT_LOST, EXPIRED }
    private String jobId;
    private String producerId;
    private Outcome outcome;
    private String reason;

    /** 只携带定位和发布结果，不携带本机绝对路径与凭据。 */
    public static HighlightReceipt of(HighlightJob job, Outcome outcome, String reason) {
        HighlightReceipt receipt = new HighlightReceipt();
        receipt.jobId = job.getJobId();
        receipt.producerId = job.getProducerId();
        receipt.outcome = outcome;
        receipt.reason = reason;
        return receipt;
    }
}
