package com.sh.task.media;

import com.sh.common.media.MediaCmd;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** 将已有的 ASS 弹幕烧录进视频副本，原样复制音轨。 */
public final class DanmakuRenderCmd {
    private static final long TIMEOUT_SECONDS = TimeUnit.HOURS.toSeconds(10);

    private DanmakuRenderCmd() {}

    /** 从源分片和对应的字幕文件生成带弹幕的视频。 */
    public static void render(Path source, Path subtitles, Path target) throws IOException, InterruptedException {
        // FFmpeg 先解析滤镜图，再解析 ASS 选项。主播名中的引号和冒号必须分别转义。
        String path = subtitles.toAbsolutePath().toString().replace("\\", "\\\\")
                .replace(":", "\\:").replace("'", "\\'\\''");
        MediaCmd.command(TIMEOUT_SECONDS, "ffmpeg", "-nostdin", "-v", "error", "-y", "-i",
                source.toString(), "-vf", "ass='" + path + "'",
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "28", "-c:a", "copy", target.toString());
    }
}
