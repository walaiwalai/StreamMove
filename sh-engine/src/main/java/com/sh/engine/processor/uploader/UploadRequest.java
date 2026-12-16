package com.sh.engine.processor.uploader;

import com.sh.engine.processor.uploader.meta.WorkMetaData;
import lombok.Getter;
import java.io.File;
import java.util.*;

/** 上传阶段交付的文件和平台元信息，上传器不回查主播数据库。 */
@Getter
public final class UploadRequest {
    private final String recordPath;
    private final List<File> videos;
    private final WorkMetaData metadata;
    private final String renameSuffix;
    private final String streamerName;

    /** files 必须已经由处理阶段确定，避免上传器混入其他业务产物。 */
    public UploadRequest(String recordPath, List<File> videos, WorkMetaData metadata, String renameSuffix, String streamerName) {
        if (recordPath == null || videos == null || videos.isEmpty()) {
            throw new IllegalArgumentException("Upload request requires a directory and media");
        }
        for (File video : videos) {
            if (video == null || !video.isFile() || video.length() <= 0) {
                throw new IllegalArgumentException("Upload media must exist and be nonempty");
            }
        }
        if (streamerName == null || streamerName.trim().isEmpty() || streamerName.equals(".") || streamerName.equals("..")
                || streamerName.contains("/") || streamerName.contains("\\")) {
            throw new IllegalArgumentException("Invalid publication directory name");
        }
        this.streamerName = streamerName;
        this.recordPath = recordPath;
        this.videos = Collections.unmodifiableList(new ArrayList<>(videos));
        this.metadata = metadata;
        this.renameSuffix = renameSuffix;
    }

    /** 单视频发布入口拒绝多文件及已丢失的媒体，不能只取第一项后声明整批成功。 */
    public File singleVideo() {
        if (videos.size() != 1) { throw new IllegalArgumentException("Single-video publication requires exactly one media file"); }
        File video = videos.get(0);
        if (!video.isFile() || video.length() <= 0) { throw new IllegalArgumentException("Publication media is unavailable"); }
        return video;
    }
}
