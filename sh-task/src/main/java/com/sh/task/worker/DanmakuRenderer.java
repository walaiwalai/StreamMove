package com.sh.task.worker;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.model.storage.RecordingProgress.VideoMetaInfo;
import com.sh.common.utils.DiskSpaceGuard;
import com.sh.common.constant.RecordingFiles;
import com.sh.task.media.DanmakuRenderCmd;
import com.sh.task.danmaku.AssWriter;
import com.sh.common.danmaku.DanmakuEntry;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Mac 逐 P 生成带弹幕的独立副本，原片留给精彩识别。 */
@Component
public class DanmakuRenderer {
    static final String OUTPUT = "danmaku";

    /** 使用 Driver 探测的分 P 起止时间，避免用 Mac 时区推算。 */
    public void render(RecordingJob job, Path directory) throws IOException, InterruptedException {
        Path work = Files.createDirectories(directory.resolve(".highlight-work"));
        Path output = Files.createDirectories(directory.resolve(OUTPUT));
        List<DanmakuEntry> rows = read(directory.resolve(RecordingJob.DANMAKU_FILE));
        for (RecordingJob.Asset video : job.getVideos()) {
            String name = video.getFilename();
            Path target = output.resolve(RecordingFiles.DAMAKU_FILE_PREFIX + name);
            if (Files.isRegularFile(target) && Files.size(target) > 0) { continue; }
            DiskSpaceGuard.writing(directory);
            Path subtitles = work.resolve(name + ".ass");
            write(rows, job.getDanmakuTracks().get(name), subtitles);
            Path pending = work.resolve("merged-" + name);
            DanmakuRenderCmd.render(directory.resolve(name), subtitles, pending);
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    /** 解析原始弹幕，依时间顺序排布字幕轨道。 */
    private List<DanmakuEntry> read(Path file) throws IOException {
        List<DanmakuEntry> rows = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                DanmakuEntry row = DanmakuEntry.fromLine(line);
                if (row != null) { rows.add(row); }
            }
        }
        rows.sort(Comparator.comparingLong(DanmakuEntry::getTimestamp));
        return rows;
    }

    /** 使用左闭右开区间，边界弹幕只出现在下一分 P。 */
    private void write(List<DanmakuEntry> rows, VideoMetaInfo info, Path target) throws IOException {
        try (AssWriter writer = new AssWriter("Live Danmaku", info.getWidth(), info.getHeight())) {
            writer.open(target.toString());
            for (DanmakuEntry row : rows) {
                if (row.getTimestamp() < info.getRecordStartTimeStamp()) { continue; }
                if (row.getTimestamp() >= info.getRecordEndTimeStamp()) { break; }
                row.setTime(row.getTimestamp() - info.getRecordStartTimeStamp());
                writer.add(row);
            }
        }
    }
}
