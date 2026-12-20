package com.sh.engine.task.highlight;

import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.bili.BiliWebVideoUploadCommand;
import com.sh.engine.model.highlight.core.HighlightContentContext;
import com.sh.engine.model.highlight.core.HighlightReviewPolicy;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import java.util.*;
import okhttp3.HttpUrl;

/** Redis 与本地任务描述协议；只存输入，不重复记录处理或投稿状态。 */
@Data
public class HighlightJob {
    public static final int SCHEMA_VERSION = 2;
    private int schemaVersion = SCHEMA_VERSION;
    private String jobId;
    private String producerId;
    private String streamerName;
    private String creatorName;
    private String gamePlayerName;
    private String recordedAt;
    private HighlightGame game;
    private PublicationPlan publication;
    private HighlightReviewPolicy reviewPolicy;
    private List<Candidate> candidates = new ArrayList<>();
    private Asset danmaku;

    /** 展示身份随任务传递，旧任务沿用原主播名，不从测试标识推断公开昵称。 */
    public HighlightContentContext contentContext() {
        return new HighlightContentContext(game,
                creatorName == null || creatorName.trim().isEmpty() ? streamerName : creatorName);
    }

    /** 拒绝跨版本、路径注入、重复素材及不支持的平台，任务边界先于任何副作用。 */
    public void validate() {
        if (schemaVersion != SCHEMA_VERSION || jobId == null || !jobId.matches("[a-f0-9]{64}")
                || producerId == null || !producerId.matches("[a-zA-Z0-9_-]{1,64}")
                || streamerName == null || streamerName.trim().isEmpty()
                || recordedAt == null || !recordedAt.matches("[0-9]{4}(-[0-9]{2}){5}")
                || reviewPolicy == null || game == null || publication == null
                || candidates == null || candidates.isEmpty()) {
            throw new IllegalArgumentException("Invalid highlight job identity or policy");
        }
        publication.validate();
        if (gamePlayerName != null && (gamePlayerName.trim().isEmpty() || gamePlayerName.length() > 64
                || gamePlayerName.matches("(?s).*\\p{Cntrl}.*"))) {
            throw new IllegalArgumentException("Invalid in-game player identity");
        }
        contentContext();
        reviewPolicy.validate();
        for (Candidate candidate : candidates) { candidate.validate(jobId); }
        if (danmaku != null) {
            danmaku.validate(jobId);
            if (danmaku.viaUpos()) { throw new IllegalArgumentException("Danmaku requires OSS"); }
        }
        Set<String> filenames = new HashSet<>();
        Set<String> objects = new HashSet<>();
        for (Asset asset : assets()) {
            if (!filenames.add(asset.getFilename()) || !objects.add(asset.getKey())) {
                throw new IllegalArgumentException("Duplicate local or remote asset identity");
            }
        }
    }

    /** 接管以后本地描述和待办只引用已验证的文件，不再持有下载授权。 */
    public void clearDownloadAuthorization() {
        for (Asset asset : assets()) { asset.clearDownloadAuthorization(); }
    }

    /** 全部明确列出的对象，清理不得扩展为前缀扫描。 */
    public List<Asset> assets() {
        List<Asset> assets = new ArrayList<>();
        for (Candidate candidate : candidates) { assets.add(candidate.getVideo()); }
        if (danmaku != null) { assets.add(danmaku); }
        return Collections.unmodifiableList(assets);
    }

    /** 重签只能更新原资产的访问凭证；全部身份检查通过后才替换，不能偷换输入。 */
    public boolean useDownloadAuthorization(List<Asset> authorized) {
        List<Asset> current = assets();
        if (authorized.size() != current.size()) { throw new IllegalArgumentException("Authorization asset count mismatch"); }
        for (int index = 0; index < current.size(); index++) {
            Asset replacement = authorized.get(index);
            if (!current.get(index).equals(replacement)) {
                throw new IllegalArgumentException("Authorization asset identity mismatch");
            }
            replacement.validateDownload();
            if (replacement.getDownloadExpiresAt() <= System.currentTimeMillis()) { return false; }
        }
        for (int index = 0; index < current.size(); index++) {
            current.get(index).setDownloadUrl(authorized.get(index).getDownloadUrl());
            current.get(index).setDownloadExpiresAt(authorized.get(index).getDownloadExpiresAt());
        }
        return true;
    }

    /** 不可变素材身份与临时访问地址分开；签名只授权下载，不参与任务身份。 */
    @Data
    public static class Asset {
        private String key;
        private String versionId;
        private String filename;
        private long bytes;
        private String sha256;
        @ToString.Exclude
        @EqualsAndHashCode.Exclude
        private String downloadUrl;
        @ToString.Exclude
        @EqualsAndHashCode.Exclude
        private String uposAuth;
        @EqualsAndHashCode.Exclude
        private long downloadExpiresAt;

        /** UPOS 引用仅用来区分交付方式，不能作为 OSS 删除目标。 */
        public boolean viaUpos() {
            return key != null && key.startsWith("upos/");
        }

        /** 换源或接管后，旧地址、凭据和接管期限同时失效。 */
        void clearDownloadAuthorization() {
            downloadUrl = null;
            uposAuth = null;
            downloadExpiresAt = 0;
        }

        /** 访问凭证不进入接管回执，driver 只按本次明确引用删除。 */
        public Asset reference() {
            Asset value = new Asset();
            value.key = key;
            value.versionId = versionId;
            value.filename = filename;
            value.bytes = bytes;
            value.sha256 = sha256;
            return value;
        }

        /** 任务只能下载 HTTPS 地址，URL 的签名参数不得输出到日志。 */
        public void validateDownload() {
            if (viaUpos()) {
                BiliWebVideoUploadCommand.validateUploadUrl(downloadUrl);
                if (uposAuth == null || !uposAuth.matches("[!-~]+") || downloadExpiresAt <= 0) {
                    throw new IllegalArgumentException("Invalid UPOS authorization");
                }
            } else if (uposAuth != null) {
                throw new IllegalArgumentException("Unexpected UPOS authorization");
            }
            HttpUrl url = HttpUrl.parse(downloadUrl == null ? "" : downloadUrl);
            if (url == null || !url.isHttps() || !url.username().isEmpty() || !url.password().isEmpty()
                    || url.fragment() != null || downloadExpiresAt <= 0) {
                throw new IllegalArgumentException("Invalid candidate download authorization");
            }
        }

        /** 每批独占命名空间；本地名称不能越出 inputs 目录。 */
        public void validate(String jobId) {
            if (key == null || !key.equals((viaUpos() ? "upos/" : "candidates/") + jobId + "/" + filename)
                    || key.contains("..") || (viaUpos() && (versionId != null || filename == null || !filename.endsWith(".mp4")))
                    || filename == null || !filename.matches("[a-zA-Z0-9_.-]+")
                    || bytes <= 0 || sha256 == null || !sha256.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid highlight object reference");
            }
        }
    }

    /** 一个候选可以包含跨分片的多段映射，PTS 对应实际编码后的媒体时间。 */
    @Data
    public static class Candidate {
        private String candidateId;
        private Asset video;
        private double duration;
        private Double timelineStart;
        private List<Double> eventSeconds = new ArrayList<>();
        private List<Double> reactionSeconds = new ArrayList<>();
        private List<SourceSlice> sources = new ArrayList<>();
        private String reason;

        /** 编码采用准确截取；源区间总长与实测时长允许容器尾帧误差。 */
        public void validate(String jobId) {
            if (candidateId == null || video == null || !Double.isFinite(duration) || duration <= 0
                    || (timelineStart != null && (!Double.isFinite(timelineStart) || timelineStart < 0))
                    || sources == null || sources.isEmpty() || reason == null) {
                throw new IllegalArgumentException("Invalid candidate mapping");
            }
            video.validate(jobId);
            double end = 0;
            for (SourceSlice slice : sources) {
                slice.validate(end);
                end += slice.getEnd() - slice.getStart();
            }
            if (Math.abs(end - duration) > .5) {
                throw new IllegalArgumentException("Candidate duration does not match source mapping");
            }
        }
    }

    /** 源身份与候选时间映射；不使用 Mac 上不存在的 driver 绝对路径。 */
    @Data
    public static class SourceSlice {
        private String source;
        private long sourceBytes;
        private double start;
        private double end;
        private double candidateStart;

        /** 分片必须按候选时间连续排列。 */
        public void validate(double expectedStart) {
            if (source == null || sourceBytes <= 0 || !Double.isFinite(start) || start < 0
                    || !Double.isFinite(end) || end <= start || !Double.isFinite(candidateStart)
                    || Math.abs(candidateStart - expectedStart) > .01) {
                throw new IllegalArgumentException("Invalid source slice");
            }
        }
    }
}
