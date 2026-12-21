package com.sh.engine.processor.plugin.highlight;

import com.sh.config.configuration.TaskMode;
import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;
import com.sh.config.utils.FileStoreUtil;
import com.sh.config.utils.DiskSpaceGuard;
import org.springframework.stereotype.Component;
import com.sh.engine.service.VideoMergeService;
import javax.annotation.Resource;
import java.util.stream.Collectors;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 准确截取并保留原分辨率音频；每个跨文件切片都有明确时间映射。 */
@Component
@TaskMode
public class CandidateMediaCutter {
    private static final long CUT_TIMEOUT_SECONDS = TimeUnit.HOURS.toSeconds(1);

    @Resource private VideoMergeService videoMergeService;

    /** 分 P 准确截取，生成本地审片输入。未完成的文件不参与恢复。 */
    public List<InputMapping> cut(Path directory, List<SeiMediaClock.Source> sources,
                                  List<CandidateRecallPlanner.Window> windows, String jobId)
            throws IOException, InterruptedException {
        DiskSpaceGuard.start(directory, 0);
        List<InputMapping> candidates = new ArrayList<>();
        for (CandidateRecallPlanner.Window window : windows) {
            String id = "clip-" + window.getStart() + "-" + window.getEnd();
            File target = directory.resolve(id + ".mp4").toFile();
            double expected = window.getEnd() - window.getStart();
            double duration;
            if (!target.isFile()) {
                List<File> pieces = pieces(directory, sources, window, id);
                File pending = directory.resolve(id + "-pending.mp4").toFile();
                combine(pieces, pending);
                for (File piece : pieces) { Files.deleteIfExists(piece.toPath()); }
                duration = MediaCmd.validateClip(pending, expected);
                Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } else {
                duration = MediaCmd.validateClip(target, expected);
            }
            InputMapping mapping = new InputMapping();
            mapping.setFile(target.getCanonicalPath());
            mapping.setBytes(target.length());
            mapping.setModified(target.lastModified());
            mapping.setDuration(duration);
            mapping.setSha256(FileStoreUtil.sha256(target));
            mapping.setTimelineOrigin(new TimelineOrigin(jobId, window.getStart()));
            mapping.setChat(window.getChat());
            for (double time : window.getEvents()) { mapping.getEventSeconds().add(time - window.getStart()); }
            for (double time : window.getReactions()) { mapping.getReactionSeconds().add(time - window.getStart()); }
            candidates.add(mapping);
        }
        return candidates;
    }

    /** 遍历与窗口相交的全部分片，不能因为跨分 P 丢掉上下文。 */
    private List<File> pieces(Path directory, List<SeiMediaClock.Source> sources,
                              CandidateRecallPlanner.Window window, String id)
            throws IOException, InterruptedException {
        List<File> pieces = new ArrayList<>();
        double offset = 0;
        for (int index = 0; index < sources.size(); index++) {
            File source = sources.get(index).getVideo();
            double length = sources.get(index).getDuration();
            double start = Math.max(0, window.getStart() - offset);
            double end = Math.min(length, window.getEnd() - offset);
            offset += length;
            if (end <= start) { continue; }
            File piece = directory.resolve(id + "-part-" + index + ".mp4").toFile();
            DiskSpaceGuard.writing(directory);
            MediaCmd.command(CUT_TIMEOUT_SECONDS, "ffmpeg", "-nostdin", "-v", "error", "-y", "-ss", Double.toString(start),
                    "-i", source.getAbsolutePath(), "-t", Double.toString(end - start), "-map", "0:v:0", "-map", "0:a:0",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "16", "-threads", "2", "-c:a", "aac", "-b:a", "192k",
                    "-avoid_negative_ts", "make_zero", piece.getAbsolutePath());
            pieces.add(piece);
        }
        return pieces;
    }

    /** 同一候选分片先合并再交付；所有本地引用均由程序生成。 */
    private void combine(List<File> pieces, File target) throws IOException, InterruptedException {
        if (pieces.isEmpty()) { throw new IOException("Candidate has no source slices"); }
        if (pieces.size() == 1) {
            Files.move(pieces.get(0).toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        List<String> paths = pieces.stream().map(File::getAbsolutePath).collect(Collectors.toList());
        if (!videoMergeService.concatWithSameVideo(paths, target)) {
            throw new IOException("Cannot concatenate candidate slices: " + target);
        }
    }

}
