package com.sh.common.media;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** 从投稿视频首帧生成 JPEG 封面。 */
public final class VideoCoverCmd {
    private static final String COVER_SCALE = "scale=trunc(iw/2)*2:trunc(ih/2)*2";

    private VideoCoverCmd() {}

    /** 输出宽高取偶数，提取失败时不能复用上次的封面。 */
    public static void extract(File video, File cover) throws IOException, InterruptedException {
        if (video.getCanonicalFile().equals(cover.getCanonicalFile())) {
            throw new IllegalArgumentException("Cover output must differ from the source video");
        }
        Files.deleteIfExists(cover.toPath());
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", video.getAbsolutePath(),
                "-vf", COVER_SCALE + ",format=yuv420p", "-frames:v", "1", "-q:v", "5",
                "-update", "1", cover.getAbsolutePath());
        if (!cover.isFile() || cover.length() == 0) {
            throw new IOException("Cannot extract publication cover, video: " + video);
        }
    }
}
