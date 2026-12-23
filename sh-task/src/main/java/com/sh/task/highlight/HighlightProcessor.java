package com.sh.task.highlight;

import com.sh.common.constant.RecordingFiles;
import com.sh.common.delivery.HighlightGame;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.utils.DiskSpaceGuard;
import com.sh.common.utils.FileStoreUtil;
import com.sh.task.highlight.analysis.SeiMediaClock;
import com.sh.task.model.*;
import com.sh.task.model.HighlightEvidence.InputMapping;
import com.sh.common.model.storage.RecordingProgress.RecordingStatus;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 只处理已落盘的精彩剪辑素材。成片和审片记录写入后，由整场任务保存插件进度。 */
@Component
@Slf4j
public class HighlightProcessor {
    public static final String EDITION = "edition.json";
    public static final String REVIEW_AUDIT = "review-audit.zip";

    @Resource private SeiMediaClock clock;
    @Resource private HighlightTimelineScanner timeline;
    @Resource private CandidateRecallPlanner planner;
    @Resource private CandidateMediaCutter cutter;
    @Resource private HighlightReviewer reviewer;
    @Resource private HighlightHeadlineWriter headlineWriter;
    @Resource private HighlightReviewCheckpoint reviewFiles;
    @Resource private HighlightAdvertisementMaskDetector maskDetector;
    @Resource private HighlightVideoRenderer renderer;
    @Resource private HighlightCoverSelector coverSelector;

    /** 按游戏复核候选，合格素材沿原合成器生成一个原子提交的成片。 */
    public RecordingStatus process(RecordingJob job, Path directory) throws Exception {
        File target = directory.resolve(RecordingFiles.HL_VIDEO).toFile();
        if (target.isFile()) { return RecordingStatus.DELIVERED; }
        File work = directory.resolve(".highlight-work").toFile();
        List<HighlightClipReview> reviewed = new ArrayList<>();
        GameHighlightRules rules = GameHighlightRules.forGame(job.getGame(), job.getGamePlayerName());
        List<File> videos = new ArrayList<>();
        for (RecordingJob.Asset video : job.getVideos()) {
            videos.add(directory.resolve(video.getFilename()).toFile());
        }
        HighlightProcessContext context = new HighlightProcessContext(directory.toString(), videos, work);
        long started = System.nanoTime();
        log.info("Highlight scan started, taskId: {}, streamer: {}, game: {}, parts: {}",
                job.getJobId(), job.getStreamerName(), job.getGame(), videos.size());
        List<SeiMediaClock.Source> sources = clock.read(videos);
        if (job.getGame() == HighlightGame.LOL && timeline.canSkipLolScan(context, sources)) {
            log.info("Highlight scan skipped, no LOL champions or minions sampled, taskId: {}, streamer: {}, parts: {}, executionMillis: {}",
                    job.getJobId(), job.getStreamerName(), sources.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return RecordingStatus.NO_HIGHLIGHT;
        }
        List<HighlightEvidence.Frame> frames = timeline.scan(context, job.getGame(), sources);
        List<CandidateRecallPlanner.Window> windows = planner.recall(context, sources, frames, job.getGame(), job.getGamePlayerName());
        log.info("Highlight scan finished, taskId: {}, streamer: {}, candidates: {}, executionMillis: {}",
                job.getJobId(), job.getStreamerName(), windows.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        if (windows.isEmpty()) { return RecordingStatus.NO_HIGHLIGHT; }
        started = System.nanoTime();
        log.info("Highlight review started, taskId: {}, streamer: {}", job.getJobId(), job.getStreamerName());
        HighlightContentContext content = new HighlightContentContext(job.getGame(), job.publicCreator());
        for (InputMapping mapping : cutter.cut(work.toPath(), sources, windows, job.getJobId())) {
            reviewed.addAll(reviewer.review(mapping, work, rules, content));
        }
        List<HighlightClipReview> ranked = reviewer.select(reviewed, work, job.getReviewPolicy(), content);
        log.info("Highlight review finished, taskId: {}, streamer: {}, selected: {}, executionMillis: {}",
                job.getJobId(), job.getStreamerName(), ranked.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return render(job, directory, ranked, content);
    }

    /** 封面和媒体内标题使用同一份事实文案，标题与音视频一起校验并原子提交。 */
    private RecordingStatus render(RecordingJob job, Path directory, List<HighlightClipReview> ranked,
                           HighlightContentContext content) throws Exception {
        File work = directory.resolve(".highlight-work").toFile();
        File target = directory.resolve(RecordingFiles.HL_VIDEO).toFile();
        List<VideoInterval> selected = new ArrayList<>();
        for (HighlightClipReview clip : ranked) { selected.addAll(clip.getOutputIntervals()); }
        if (selected.isEmpty()) { return RecordingStatus.NO_HIGHLIGHT; }
        DiskSpaceGuard.writing(directory);
        long started = System.nanoTime();
        log.info("Highlight production started, taskId: {}, streamer: {}, clips: {}",
                job.getJobId(), job.getStreamerName(), ranked.size());
        HighlightHeadlineWriter.Headline headline = headlineWriter.write(content, ranked, work);
        if (headline.getOrigin() == HighlightHeadlineWriter.Origin.DRAFT_REJECTED) {
            log.info("Highlight production finished, taskId: {}, streamer: {}, outcome: {}, executionMillis: {}",
                    job.getJobId(), job.getStreamerName(), RecordingStatus.HEADLINE_REJECTED, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return RecordingStatus.HEADLINE_REJECTED;
        }
        if (headline.getOrigin() != HighlightHeadlineWriter.Origin.GENERATED) {
            throw new StreamMoveException(ErrorCode.PROCESS_LATER, "Approved highlight headline is not available: " + headline.getOrigin());
        }
        String title = headline.getTitle();
        HighlightMaskPlan masks = maskDetector.detect(selected, work,
                new HashSet<>(Arrays.asList(content.getCreator(), job.getGamePlayerName())));
        File rendered = new File(work, "highlight.rendered.mp4");
        HighlightCover cover = coverSelector.select(ranked.get(0), content, title, masks, work);
        boolean success = renderer.mergeWithCover(selected, rendered, cover, masks, job.getGame());
        if (!success || !rendered.isFile() || rendered.length() <= 0) {
            throw new StreamMoveException(ErrorCode.PROCESS_PLUGIN_FAILED, "Cannot render highlight deliverable");
        }
        File pending = new File(work, "highlight.pending.mp4");
        HighlightVideoRenderer.writeTitle(rendered, pending, title);
        HighlightVideoRenderer.validateClip(pending, HighlightVideoRenderer.highlightDuration(selected));
        try (FileChannel channel = FileChannel.open(pending.toPath(), StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Path metadata = directory.resolve(RecordingFiles.RECORD_METADATA_DIRECTORY);
        FileStoreUtil.saveAtomically(metadata.resolve(EDITION).toFile(), new EditionAudit(content, ranked, title));
        reviewFiles.archiveAudits(work, metadata.resolve(REVIEW_AUDIT).toFile());
        Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        FileStoreUtil.forceDirectory(directory);
        log.info("Highlight production finished, taskId: {}, streamer: {}, bytes: {}, executionMillis: {}",
                job.getJobId(), job.getStreamerName(), target.length(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return RecordingStatus.DELIVERED;
    }

    @Getter
    @AllArgsConstructor
    private static final class EditionAudit {
        private final HighlightContentContext context;
        private final List<HighlightClipReview> selected;
        private final String title;
    }
}
