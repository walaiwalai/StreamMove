package com.sh.engine.task.highlight;

import lombok.Data;

/** 本地任务索引，仅用于调度、去重和清理。 */
@Data
public class LocalHighlightTask {
    public enum Outcome { PUBLISHED, DELIVERED, HEADLINE_REJECTED, NO_HIGHLIGHT, INPUT_LOST, EXPIRED }
    private String jobId;
    private String streamerName;
    private String recordedAt;
    private Outcome outcome;
    private String reason;

    /** 读取索引时核对任务和录制时间。 */
    public void validate(String id) {
        if (id == null || !id.equals(jobId) || !id.matches("[a-f0-9]{64}") || streamerName == null
                || recordedAt == null
                || !recordedAt.matches("[0-9]{4}(-[0-9]{2}){5}")) {
            throw new IllegalArgumentException("Invalid local task identity");
        }
    }

    /** 保存本地处理结果。 */
    public LocalHighlightTask finish(Outcome result, String detail) {
        outcome = result;
        reason = detail;
        return this;
    }

    /** 只携带定位和发布结果，不携带本机绝对路径与凭据。 */
    public static LocalHighlightTask pending(HighlightJob job) {
        LocalHighlightTask task = new LocalHighlightTask();
        task.jobId = job.getJobId();
        task.streamerName = job.getStreamerName();
        task.recordedAt = job.getRecordedAt();
        return task;
    }
}
