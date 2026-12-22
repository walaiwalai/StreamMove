package com.sh.common.delivery;

import com.sh.common.constant.RecordingFiles;
import com.sh.common.utils.VideoFileUtil;
import java.io.File;
import com.sh.common.model.storage.RecordingProgress.VideoMetaInfo;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import java.util.*;
import okhttp3.HttpUrl;

/** 整场录像的交付协议，支持弹幕合成、精彩剪辑或两者同时执行。只存输入，不记录处理或投稿进度。 */
@Data
public class RecordingJob {
    public static final String DANMAKU_FILE = RecordingFiles.DAMAKU_TXT_ALL_FILE;
    /** 与历史场次状态文件中的弹幕合成进度标识保持一致。 */
    public static final String DANMAKU_PLUGIN = "DAMAKU_MERGE";
    public static final int SCHEMA_VERSION = 4;
    private int schemaVersion = SCHEMA_VERSION;
    private String jobId;
    private String streamerName;
    private String creatorName;
    private String gamePlayerName;
    private String recordedAt;
    private HighlightGame game;
    private PublicationPlan publication;
    private HighlightReviewPolicy reviewPolicy;
    private List<Asset> videos = new ArrayList<>();
    private Asset danmaku;
    private Map<String, VideoMetaInfo> danmakuTracks = new LinkedHashMap<>();

    /** 展示身份随任务传递，未配置昵称时使用主播名，不从测试标识推断公开昵称。 */
    public String publicCreator() {
        String creator = creatorName == null || creatorName.trim().isEmpty() ? streamerName : creatorName;
        if (creator == null || creator.trim().isEmpty() || creator.matches("(?s).*\\p{Cntrl}.*")) {
            throw new IllegalArgumentException("Invalid highlight creator identity");
        }
        return creator.trim();
    }

    /** 拒绝跨版本、路径注入、重复素材及不支持的平台，任务边界先于任何副作用。 */
    public void validate() {
        if (schemaVersion != SCHEMA_VERSION || jobId == null || !jobId.matches("[a-f0-9]{64}")
                || streamerName == null || streamerName.trim().isEmpty()
                || recordedAt == null || !recordedAt.matches("[0-9]{4}(-[0-9]{2}){5}")
                || danmakuTracks == null || publication == null
                || videos == null || videos.isEmpty()) {
            throw new IllegalArgumentException("Invalid recording job identity or policy");
        }
        publication.validate();
        if (gamePlayerName != null && (gamePlayerName.trim().isEmpty() || gamePlayerName.length() > 64
                || gamePlayerName.matches("(?s).*\\p{Cntrl}.*"))) {
            throw new IllegalArgumentException("Invalid in-game player identity");
        }
        if (game != null) {
            publicCreator();
            if (reviewPolicy == null) { throw new IllegalArgumentException("Missing review policy"); }
            reviewPolicy.validate();
        } else if (danmakuTracks.isEmpty() || !publication.getPlatforms().isEmpty()) {
            throw new IllegalArgumentException("Invalid local danmaku delivery");
        }
        if (!danmakuTracks.isEmpty() && (danmaku == null || danmakuTracks.size() != videos.size())) {
            throw new IllegalArgumentException("Incomplete danmaku inputs");
        }
        int previous = 0;
        for (Asset video : videos) {
            if (video == null || video.filename == null || !video.filename.matches("P[0-9]{1,9}\\.mp4")) {
                throw new IllegalArgumentException("Invalid recording filename");
            }
            video.validate();
            if (!danmakuTracks.isEmpty()) {
                VideoMetaInfo info = danmakuTracks.get(video.filename);
                if (info == null || info.getWidth() <= 0 || info.getHeight() <= 0
                        || info.getRecordEndTimeStamp() <= info.getRecordStartTimeStamp()) {
                    throw new IllegalArgumentException("Invalid recording timing");
                }
            }
            int index = VideoFileUtil.getVideoIndex(new File(video.filename));
            if (index <= previous) { throw new IllegalArgumentException("Invalid recording order"); }
            previous = index;
        }
        if (danmaku != null) {
            if (!DANMAKU_FILE.equals(danmaku.filename)) { throw new IllegalArgumentException("Invalid danmaku file"); }
            danmaku.validate();
        }
    }

    /** 落盘后本地描述和待办只引用已验证的文件，不再持有下载授权。 */
    public void clearDownloadAuthorization() {
        for (Asset asset : assets()) { asset.clearDownloadAuthorization(); }
    }

    /** 按视频、弹幕顺序列出下载素材。 */
    public List<Asset> assets() {
        List<Asset> assets = new ArrayList<>(videos);
        if (danmaku != null) { assets.add(danmaku); }
        return Collections.unmodifiableList(assets);
    }

    /** 不可变素材身份与临时访问地址分开；签名只授权下载，不参与任务身份。 */
    @Data
    public static class Asset {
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

        /** 清除临时下载地址和授权。 */
        void clearDownloadAuthorization() {
            downloadUrl = null;
            uposAuth = null;
            downloadExpiresAt = 0;
        }

        /** 任务只能下载 HTTPS 地址，URL 的签名参数不得输出到日志。 */
        public void validateDownload() {
            if (!DANMAKU_FILE.equals(filename)) {
                UposUrl.validate(downloadUrl);
                if (uposAuth == null || !uposAuth.matches("[!-~]+")) {
                    throw new IllegalArgumentException("Invalid UPOS authorization");
                }
            } else if (uposAuth != null) {
                throw new IllegalArgumentException("Unexpected UPOS authorization");
            }
            HttpUrl url = HttpUrl.parse(downloadUrl == null ? "" : downloadUrl);
            if (url == null || !url.isHttps() || !url.username().isEmpty() || !url.password().isEmpty()
                    || url.fragment() != null || downloadExpiresAt <= 0) {
                throw new IllegalArgumentException("Invalid recording download authorization");
            }
        }

        /** 只接受本次生成的文件名和有效摘要。 */
        private void validate() {
            if (bytes <= 0 || sha256 == null || !sha256.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid recording object reference");
            }
        }
    }
}
