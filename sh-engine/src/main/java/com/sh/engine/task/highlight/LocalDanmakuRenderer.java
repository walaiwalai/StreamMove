package com.sh.engine.task.highlight;

import com.sh.config.configuration.TaskMode;
import com.sh.config.model.storage.FileStatusModel.VideoMetaInfo;
import com.sh.config.utils.DiskSpaceGuard;
import com.sh.engine.constant.RecordConstant;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.processor.recorder.danmu.AssWriter;
import com.sh.engine.processor.recorder.danmu.SimpleDanmaku;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Mac 逐 P 生成带弹幕的独立副本，原片留给精彩识别。 */
@Component
@TaskMode
public class LocalDanmakuRenderer {
    static final String OUTPUT = "danmaku";
    private static final long TIMEOUT_SECONDS = TimeUnit.HOURS.toSeconds(10);

    /** 使用 Driver 探测的分 P 起止时间，避免用 Mac 时区推算。 */
    public void render(HighlightJob job, Path directory) throws IOException, InterruptedException {
        Path inputs = directory.resolve(".highlight-work/inputs");
        Path output = Files.createDirectories(directory.resolve(OUTPUT));
        List<SimpleDanmaku> rows = read(inputs.resolve(HighlightJob.DANMAKU_FILE));
        for (HighlightJob.Asset video : job.getVideos()) {
            String name = video.getFilename();
            Path target = output.resolve(RecordConstant.DAMAKU_FILE_PREFIX + name);
            if (Files.isRegularFile(target) && Files.size(target) > 0) { continue; }
            DiskSpaceGuard.writing(directory);
            Path subtitles = inputs.resolve(name + ".ass");
            write(rows, job.getDanmakuTracks().get(name), subtitles);
            Path pending = inputs.resolve("merged-" + name);
            // FFmpeg 先解析滤镜图，再解析 ASS 选项。主播名中的引号和冒号必须分别转义。
            String path = subtitles.toAbsolutePath().toString().replace("\\", "\\\\")
                    .replace(":", "\\:").replace("'", "\\'\\''");
            MediaCmd.command(TIMEOUT_SECONDS, "ffmpeg", "-nostdin", "-v", "error", "-y", "-i",
                    inputs.resolve(name).toString(), "-vf", "ass='" + path + "'",
                    "-c:v", "libx264", "-preset", "ultrafast", "-crf", "28", "-c:a", "copy", pending.toString());
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    /** 解析原始弹幕，依时间顺序排布字幕轨道。 */
    private List<SimpleDanmaku> read(Path file) throws IOException {
        List<SimpleDanmaku> rows = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                SimpleDanmaku row = SimpleDanmaku.fromLine(line);
                if (row != null) { rows.add(row); }
            }
        }
        rows.sort(Comparator.comparingLong(SimpleDanmaku::getTimestamp));
        return rows;
    }

    /** 使用左闭右开区间，边界弹幕只出现在下一分 P。 */
    private void write(List<SimpleDanmaku> rows, VideoMetaInfo info, Path target) throws IOException {
        try (AssWriter writer = new AssWriter("Live Danmaku", info.getWidth(), info.getHeight())) {
            writer.open(target.toString());
            for (SimpleDanmaku row : rows) {
                if (row.getTimestamp() < info.getRecordStartTimeStamp()) { continue; }
                if (row.getTimestamp() >= info.getRecordEndTimeStamp()) { break; }
                row.setTime(row.getTimestamp() - info.getRecordStartTimeStamp());
                writer.add(row);
            }
        }
    }
}
