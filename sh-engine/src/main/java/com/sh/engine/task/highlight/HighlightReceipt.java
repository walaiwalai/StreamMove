package com.sh.engine.task.highlight;

import lombok.Data;

/** 发布回执协议；不更新数据库流量，也不驱动云端原片清理。 */
@Data
public class HighlightReceipt {
    public enum Outcome { PUBLISHED, DELIVERED, HEADLINE_REJECTED, NO_HIGHLIGHT, INPUT_LOST, EXPIRED }
    private String jobId;
    private String producerId;
    private String streamerName;
    private String recordedAt;
    private Outcome outcome;
    private String reason;

    /** 回执尚无结果时只保留本地定位信息，整批素材丢失也能向原 driver 报告。 */
    public void validate(String id) {
        if (id == null || !id.equals(jobId) || !id.matches("[a-f0-9]{64}") || producerId == null
                || !producerId.matches("[a-zA-Z0-9_-]{1,64}") || recordedAt == null
                || !recordedAt.matches("[0-9]{4}(-[0-9]{2}){5}")) {
            throw new IllegalArgumentException("Invalid local receipt identity");
        }
    }

    /** 将本地待办写成最终回执，身份不依赖已经丢失的素材目录。 */
    public HighlightReceipt finish(Outcome result, String detail) {
        outcome = result;
        reason = detail;
        return this;
    }

    /** 只携带定位和发布结果，不携带本机绝对路径与凭据。 */
    public static HighlightReceipt pending(HighlightJob job) {
        HighlightReceipt receipt = new HighlightReceipt();
        receipt.jobId = job.getJobId();
        receipt.producerId = job.getProducerId();
        receipt.streamerName = job.getStreamerName();
        receipt.recordedAt = job.getRecordedAt();
        return receipt;
    }
}
