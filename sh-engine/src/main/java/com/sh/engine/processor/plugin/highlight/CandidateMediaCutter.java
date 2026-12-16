package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.HighlightProcessContext;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.task.highlight.HighlightJob.*;
import com.sh.config.utils.DiskSpaceGuard;
import org.springframework.stereotype.Component;
import com.sh.engine.service.VideoMergeService;
import javax.annotation.Resource;
import java.util.stream.Collectors;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** 准确截取并保留原分辨率音频；每个跨文件切片都有明确时间映射。 */
@Component
public class CandidateMediaCutter {
    @Resource private VideoMergeService videoMergeService;

    /** 粗剪使用准确 seek 重编码，消除码流复制的关键帧偏移，不降低候选分辨率。 */
    public List<Candidate> cut(HighlightProcessContext context, List<CandidateRecallPlanner.Window> windows)
            throws IOException, InterruptedException {
        Path directory = context.getWorkDirectory().toPath();
        DiskSpaceGuard.start(directory, 0);
        List<Double> durations = new ArrayList<>();
        for (File source : context.getSourceVideos()) { durations.add(MediaCmd.duration(source)); }
        List<Candidate> candidates = new ArrayList<>();
        for (int index = 0; index < windows.size(); index++) {
            CandidateRecallPlanner.Window window = windows.get(index);
            Candidate candidate = new Candidate();
            candidate.setCandidateId(String.format(Locale.ROOT, "c%03d", index + 1));
            candidate.setReason(window.getReason());
            candidate.setTimelineStart(window.getStart());
            for (double time : window.getEvents()) { candidate.getEventSeconds().add(time - window.getStart()); }
            for (double time : window.getReactions()) { candidate.getReactionSeconds().add(time - window.getStart()); }
            File target = directory.resolve(candidate.getCandidateId() + ".mp4").toFile();
            List<File> pieces = pieces(context, durations, window, candidate);
            combine(pieces, target);
            candidate.setDuration(MediaCmd.validateClip(target, window.getEnd() - window.getStart()));
            candidates.add(candidate);
        }
        return candidates;
    }

    /** 遍历与窗口相交的全部分片，不能因为跨分 P 丢掉上下文。 */
    private List<File> pieces(HighlightProcessContext context, List<Double> durations,
                              CandidateRecallPlanner.Window window, Candidate candidate)
            throws IOException, InterruptedException {
        List<File> pieces = new ArrayList<>();
        double offset = 0, candidateStart = 0;
        for (int index = 0; index < context.getSourceVideos().size(); index++) {
            File source = context.getSourceVideos().get(index);
            double length = durations.get(index);
            double start = Math.max(0, window.getStart() - offset);
            double end = Math.min(length, window.getEnd() - offset);
            offset += length;
            if (end <= start) { continue; }
            SourceSlice mapping = new SourceSlice();
            mapping.setSource(source.getName());
            mapping.setSourceBytes(source.length());
            mapping.setStart(start);
            mapping.setEnd(end);
            mapping.setCandidateStart(candidateStart);
            candidate.getSources().add(mapping);
            File piece = new File(context.getWorkDirectory(), candidate.getCandidateId() + "-part-" + index + ".mp4");
            DiskSpaceGuard.writing(context.getWorkDirectory().toPath());
            MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-ss", Double.toString(start),
                    "-i", source.getAbsolutePath(), "-t", Double.toString(end - start), "-map", "0:v:0", "-map", "0:a:0",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "16", "-threads", "2", "-c:a", "aac", "-b:a", "192k",
                    "-avoid_negative_ts", "make_zero", piece.getAbsolutePath());
            pieces.add(piece);
            candidateStart += end - start;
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
