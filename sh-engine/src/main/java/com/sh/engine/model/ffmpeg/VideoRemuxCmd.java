package com.sh.engine.model.ffmpeg;

import com.sh.common.media.MediaCmd;

import java.io.File;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Driver 原片转封装，保留录制时的音视频编码。 */
public final class VideoRemuxCmd {
    private static final long REMUX_TIMEOUT_SECONDS = TimeUnit.HOURS.toSeconds(2);

    private VideoRemuxCmd() {}

    /** 目标可能是无 MP4 后缀的临时文件，显式指定容器并检查输出。 */
    public static boolean toMp4(File source, File target) {
        return MediaCmd.run(REMUX_TIMEOUT_SECONDS, Arrays.asList("ffmpeg", "-nostdin", "-y", "-v", "error",
                "-threads", "2", "-i", source.getAbsolutePath(), "-c", "copy", "-movflags", "faststart",
                "-f", "mp4", target.getAbsolutePath())) && target.length() > 0;
    }

    /** 拼接前把 H.264 分片转为 Annex B 格式的 MPEG-TS。 */
    public static boolean toTransportStream(File source, File target) {
        return MediaCmd.run(MediaCmd.MERGE_TIMEOUT_SECONDS, Arrays.asList("ffmpeg", "-nostdin", "-y", "-loglevel", "error",
                "-i", source.getPath(), "-c", "copy", "-bsf:v", "h264_mp4toannexb", "-f", "mpegts", target.getAbsolutePath()));
    }
}
