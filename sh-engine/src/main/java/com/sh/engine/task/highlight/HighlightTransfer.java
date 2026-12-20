package com.sh.engine.task.highlight;

import lombok.Data;
import java.util.*;

/** 素材交接控制消息；接管确认和重签请求均不表示精剪完成。 */
@Data
public class HighlightTransfer {
    public enum Kind { ACCEPTED, RENEW_DOWNLOADS, REFRESH_ASSET }
    private Kind kind;
    private String jobId;
    private String producerId;
    private List<HighlightJob.Asset> assets = new ArrayList<>();

    /** 只回传明确对象版本，不回传签名地址、本地路径或凭据。 */
    public static HighlightTransfer of(HighlightJob job, Kind kind) {
        HighlightTransfer value = new HighlightTransfer();
        value.kind = kind;
        value.jobId = job.getJobId();
        value.producerId = job.getProducerId();
        for (HighlightJob.Asset asset : job.assets()) { value.assets.add(asset.reference()); }
        value.validate();
        return value;
    }

    /** 删除范围只能是该批列出的对象，不能扩大为桶或前缀扫描。 */
    public void validate() {
        if (kind == null || jobId == null || !jobId.matches("[a-f0-9]{64}") || producerId == null
                || !producerId.matches("[a-zA-Z0-9_-]{1,64}") || assets == null || assets.isEmpty()) {
            throw new IllegalArgumentException("Invalid candidate takeover identity");
        }
        Set<String> keys = new HashSet<>();
        for (HighlightJob.Asset asset : assets) {
            asset.validate(jobId);
            if (!keys.add(asset.getKey())) { throw new IllegalArgumentException("Duplicate takeover asset"); }
        }
    }
}
