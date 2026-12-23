package com.sh.task.media;

import com.sh.common.media.MediaCmd;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Task 粗剪统一编码，保证跨分 P 的片段可以直接拼接。 */
public final class VideoCutCmd {
    private static final long CUT_TIMEOUT_SECONDS = TimeUnit.HOURS.toSeconds(1);

    private VideoCutCmd() {}

    /** 起止时间均为源分片内的秒数，保留第一路视频和音频。 */
    public static void cut(File source, double start, double end, File target) throws IOException, InterruptedException {
        MediaCmd.command(CUT_TIMEOUT_SECONDS, "ffmpeg", "-nostdin", "-v", "error", "-y", "-ss", Double.toString(start),
                "-i", source.getAbsolutePath(), "-t", Double.toString(end - start), "-map", "0:v:0", "-map", "0:a:0",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "16", "-threads", "2", "-c:a", "aac", "-b:a", "192k",
                "-avoid_negative_ts", "make_zero", target.getAbsolutePath());
    }
}
