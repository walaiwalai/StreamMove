package com.sh.engine.task.highlight;

import com.sh.config.configuration.TaskMode;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.sh.config.exception.*;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.config.utils.*;
import com.sh.engine.constant.RecordConstant;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.model.highlight.core.HighlightEvidence.InputMapping;
import com.sh.engine.model.highlight.VideoInterval;
import com.sh.engine.processor.plugin.highlight.*;
import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.processor.uploader.*;
import com.sh.engine.service.VideoMergeService;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 整场下载、本地召回、剪辑和发布；所有重试进度沿用 FileStatus。 */
@Component
@TaskMode
@Slf4j
public class HighlightTaskHandler {
    @Resource private RecordingDownloader downloader;
    @Resource private TaskLocalFiles localFiles;
    @Resource private LocalDanmakuRenderer danmakuRenderer;
    @Resource private SeiMediaClock clock;
    @Resource private HighlightTimelineProvider timeline;
    @Resource private CandidateRecallPlanner planner;
    @Resource private CandidateMediaCutter cutter;
    @Resource private LocalHighlightReviewer reviewer;
    @Resource private HighlightHeadlineWriter headlineWriter;
    @Resource private HighlightReviewCheckpoint reviewFiles;
    @Resource private HighlightAdvertisementMaskDetector maskDetector;
    @Resource private VideoMergeService videoMergeService;

    /** 只读取已接收的本地输入，素材丢失时记录本地终态。 */
    public LocalHighlightTask handle(LocalHighlightTask task) throws Exception {
        Path directory = localFiles.directory(task);
        Path descriptor = localFiles.checkedDescriptor(directory, task);
        if (Files.notExists(descriptor)) {
            return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Accepted task descriptor was lost");
        }
        File output = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        boolean expired = localFiles.expired(descriptor);
        if (expired && !output.isFile()) {
            return task.finish(LocalHighlightTask.Outcome.EXPIRED, "Local review retention expired");
        }
        HighlightJob job;
        FileStatusModel status;
        try {
            job = JSON.parseObject(Files.readAllBytes(descriptor), HighlightJob.class);
            if (job == null) { throw new IOException("Empty highlight descriptor"); }
            job.validate();
            if (!task.getJobId().equals(job.getJobId())
                    || !task.getRecordedAt().equals(job.getRecordedAt())
                    || !task.getStreamerName().equals(job.getStreamerName())) {
                return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Local descriptor identity mismatch");
            }
            if (Files.notExists(directory.resolve("fileStatus.json"))) {
                return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Accepted publication progress was lost");
            }
            status = status(directory);
        } catch (IOException | JSONException | IllegalArgumentException error) {
            if (!expired) { throw error; }
            return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Accepted local progress is unreadable");
        }
        List<String> platforms = job.getPublication().getPlatforms();
        // 最后一个平台成功后会清除失败时间，结果落盘前重启也要优先恢复已完成结果。
        if (!platforms.isEmpty() && status.getFinishedPlatforms().containsAll(platforms)) {
            return task.finish(LocalHighlightTask.Outcome.PUBLISHED, "Publication completed");
        }
        long failedAt = status.getEarliestPostFailureTime(platforms);
        if (expired && failedAt <= 0) {
            return task.finish(LocalHighlightTask.Outcome.EXPIRED, "Local review retention expired");
        }
        if (failedAt > 0 && System.currentTimeMillis() - failedAt >= TimeUnit.HOURS.toMillis(job.getPublication().getFailedUploadHours())) {
            return task.finish(LocalHighlightTask.Outcome.EXPIRED, "Publication retention expired");
        }
        return resume(task, job, directory, status);
    }

    /** 按已有插件和平台完成记录恢复，已生成成片时只重试未成功的发布。 */
    private LocalHighlightTask resume(LocalHighlightTask task, HighlightJob job, Path directory,
                                    FileStatusModel status) throws Exception {
        File output = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        String merge = ProcessPluginEnum.DAMAKU_MERGE.getType();
        String plugin = job.getGame() == null ? null : job.getGame().getPlugin();
        boolean needsMerge = !job.getDanmakuTracks().isEmpty() && !status.isFinishedPlugin(merge);
        boolean needsEdit = plugin != null && !status.isFinishedPlugin(plugin);
        if ((needsMerge || needsEdit) && !validInputs(job, directory)) {
            return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Accepted local input was lost");
        }
        if (needsMerge) {
            danmakuRenderer.render(job, directory);
            status.finishPlugin(merge);
            status.writeSelfToFile(directory.toString());
        }
        if (job.getGame() == null) {
            return task.finish(LocalHighlightTask.Outcome.DELIVERED, "Local danmaku recording completed");
        }
        if (status.isFinishedPlugin(plugin) && status.getMetaMap().containsKey(RecordConstant.HL_VIDEO)
                && (!output.isFile() || output.length() == 0)) {
            return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Completed output was lost; no automatic rebuild");
        }
        if (needsEdit) {
            if (edit(job, directory) == LocalHighlightTask.Outcome.HEADLINE_REJECTED) {
                return task.finish(LocalHighlightTask.Outcome.HEADLINE_REJECTED, "Headline rejected after review");
            }
            status = status(directory);
            if (Files.isRegularFile(directory.resolve(RecordConstant.HL_VIDEO))) {
                status.getMetaMap().put(RecordConstant.HL_VIDEO, new FileStatusModel.VideoMetaInfo());
            }
            status.finishPlugin(plugin);
            status.writeSelfToFile(directory.toString());
        }
        if (!output.isFile()) {
            return task.finish(LocalHighlightTask.Outcome.NO_HIGHLIGHT, "No candidate passed evidence review");
        }
        try { localFiles.compact(directory); }
        catch (IOException error) { log.warn("Completed highlight work cleanup deferred, jobId: {}", job.getJobId(), error); }
        boolean publishing = !job.getPublication().getPlatforms().isEmpty();
        if (publishing) { publish(job, directory, output); }
        return task.finish(publishing ? LocalHighlightTask.Outcome.PUBLISHED : LocalHighlightTask.Outcome.DELIVERED,
                publishing ? "Publication completed" : "Local deliverable retained without publication targets");
    }

    /** 下载校验后提交到主播场次目录，精剪和发布只使用本地文件。 */
    public LocalHighlightTask prepare(HighlightJob job) throws Exception {
        job.validate();
        LocalHighlightTask task = LocalHighlightTask.pending(job);
        Path record, directory, descriptor;
        try {
            record = localFiles.directory(task);
            directory = Files.exists(record) ? record : localFiles.staging(task);
            descriptor = localFiles.checkedDescriptor(directory, task);
            if (!Files.isRegularFile(descriptor)) {
                if (directory.equals(record) || Files.exists(directory.resolve("fileStatus.json"))) {
                    throw new IOException("Recording directory already in use: " + directory);
                }
                for (HighlightJob.Asset asset : job.assets()) { asset.validateDownload(); }
                if (!downloadInputs(job, task)) {
                    return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Recording input is unavailable");
                }
            }
        } catch (IOException error) {
            // 目录准入和下载都可能受阻。只在尚未接收且授权全部过期时释放待办。
            long now = System.currentTimeMillis();
            boolean expired = job.assets().stream().allMatch(asset ->
                    asset.getDownloadExpiresAt() > 0 && asset.getDownloadExpiresAt() <= now);
            if (Thread.currentThread().isInterrupted() || !expired) { throw error; }
            log.warn("Expired recording intake failed, jobId: {}, errorType: {}", job.getJobId(), error.getClass().getName());
            return task.finish(LocalHighlightTask.Outcome.EXPIRED, "Download window expired during local intake");
        }
        // 本地恢复和提交不受下载授权期限影响。
        job.clearDownloadAuthorization();
        if (Files.isRegularFile(descriptor)) {
            validateDescriptor(job, descriptor);
            if (!Files.isRegularFile(directory.resolve(RecordConstant.HL_VIDEO)) && !validInputs(job, directory)) {
                return task.finish(LocalHighlightTask.Outcome.INPUT_LOST, "Pending local input was lost");
            }
        } else {
            FileStoreUtil.saveAtomically(descriptor.toFile(), job);
        }
        File progress = directory.resolve("fileStatus.json").toFile();
        if (!progress.exists()) { FileStoreUtil.saveAtomically(progress, new FileStatusModel()); }
        if (!record.equals(directory)) {
            // 下载期间主播目录或场次可能改变，移动前重新检查路径和占用。
            if (Files.exists(localFiles.directory(task))) {
                throw new IOException("Recording directory already in use: " + record);
            }
            Files.createDirectories(record.getParent());
            Files.move(directory, record, StandardCopyOption.ATOMIC_MOVE);
            FileStoreUtil.forceDirectory(record.getParent());
        }
        return task;
    }

    /** 重复消息只允许引用同一个不可变输入，不能借 jobId 替换其他任务文件。 */
    private void validateDescriptor(HighlightJob job, Path descriptor) throws IOException {
        HighlightJob saved = JSON.parseObject(Files.readAllBytes(descriptor), HighlightJob.class);
        if (!job.equals(saved)) {
            throw new IOException("Job identity conflicts with durable local descriptor");
        }
    }

    /** 重复接收和开始精剪时只核对本地文件，不能凭描述文件存在推断媒体仍完整。 */
    private boolean validInputs(HighlightJob job, Path directory) throws IOException {
        Path inputs = directory.resolve(".highlight-work/inputs");
        for (HighlightJob.Asset asset : job.assets()) {
            if (!RecordingDownloader.valid(asset, inputs.resolve(asset.getFilename()))) { return false; }
        }
        return true;
    }

    /** 仅首次接收允许下载；中断后由下载器复用已经校验的文件。 */
    private boolean downloadInputs(HighlightJob job, LocalHighlightTask task) throws Exception {
        Path directory = localFiles.staging(task);
        Path inputs = directory.resolve(".highlight-work/inputs");
        long bytes = 0;
        for (HighlightJob.Asset asset : job.assets()) { bytes = Math.addExact(bytes, asset.getBytes()); }
        DiskSpaceGuard.start(directory, Math.multiplyExact(bytes, 3));
        for (HighlightJob.Asset asset : job.assets()) {
            DiskSpaceGuard.writing(directory);
            Path target = inputs.resolve(asset.getFilename());
            if (Files.isSymbolicLink(inputs) || Files.isSymbolicLink(target)
                    || Files.isSymbolicLink(inputs.resolve(asset.getFilename() + ".part"))) {
                throw new IOException("Refusing linked recording download: " + target);
            }
            if (!downloader.download(asset, target)) { return false; }
            localFiles.staging(task);
        }
        localFiles.checkedDescriptor(directory, task);
        return true;
    }

    /** 按游戏复核候选，合格素材沿原合成器生成一个原子提交的成片。 */
    private LocalHighlightTask.Outcome edit(HighlightJob job, Path directory) throws Exception {
        File target = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        if (target.isFile()) { return LocalHighlightTask.Outcome.DELIVERED; }
        File work = directory.resolve(".highlight-work").toFile();
        List<HighlightClipReview> reviewed = new ArrayList<>();
        RemoteHighlightRules rules = RemoteHighlightRules.forGame(job.getGame(), job.getGamePlayerName());
        List<File> videos = new ArrayList<>();
        for (HighlightJob.Asset video : job.getVideos()) {
            videos.add(new File(work, "inputs/" + video.getFilename()));
        }
        HighlightProcessContext context = new HighlightProcessContext(directory.toString(), videos, work);
        List<SeiMediaClock.Source> sources = clock.read(videos);
        List<HighlightEvidence.Frame> frames = timeline.scan(context, job.getGame(), sources);
        List<CandidateRecallPlanner.Window> windows = planner.recall(context, sources, frames, job.getGame(), job.getGamePlayerName());
        if (windows.isEmpty()) { return LocalHighlightTask.Outcome.NO_HIGHLIGHT; }
        for (InputMapping mapping : cutter.cut(work.toPath(), sources, windows, job.getJobId())) {
            reviewed.addAll(reviewer.review(mapping, work, rules, job.contentContext()));
        }
        List<HighlightClipReview> ranked = reviewer.select(reviewed, work, job.getReviewPolicy(), job.contentContext());
        return render(job, directory, ranked);
    }

    /** 封面和媒体内标题使用同一份事实文案，标题与音视频一起校验并原子提交。 */
    private LocalHighlightTask.Outcome render(HighlightJob job, Path directory, List<HighlightClipReview> ranked) throws Exception {
        File work = directory.resolve(".highlight-work").toFile();
        File target = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        List<VideoInterval> selected = new ArrayList<>();
        for (HighlightClipReview clip : ranked) { selected.addAll(clip.getOutputIntervals()); }
        if (selected.isEmpty()) { return LocalHighlightTask.Outcome.NO_HIGHLIGHT; }
        DiskSpaceGuard.writing(directory);
        HighlightHeadlineWriter.Headline headline = headlineWriter.write(job.contentContext(), ranked, work);
        if (headline.getOrigin() == HighlightHeadlineWriter.Origin.DRAFT_REJECTED) {
            return LocalHighlightTask.Outcome.HEADLINE_REJECTED;
        }
        if (headline.getOrigin() != HighlightHeadlineWriter.Origin.GENERATED) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Approved highlight headline is not available: " + headline.getOrigin());
        }
        String title = headline.getTitle();
        HighlightMaskPlan masks = maskDetector.detect(selected, work,
                new HashSet<>(Arrays.asList(job.contentContext().getCreator(), job.getGamePlayerName())));
        File rendered = new File(work, "highlight.rendered.mp4");
        boolean success = job.getGame().getOutputMode() == HighlightOutputMode.MERGED_VERTICAL_WITH_COVER
                ? videoMergeService.mergeVerticalHighlightWithCover(selected, rendered, title, masks)
                : videoMergeService.mergeHighlightWithCover(selected, rendered, title, masks);
        if (!success || !rendered.isFile() || rendered.length() <= 0) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_PLUGIN_FAILED, "Cannot render highlight deliverable");
        }
        File pending = new File(work, "highlight.pending.mp4");
        MediaCmd.writeTitle(rendered, pending, title);
        MediaCmd.validateClip(pending, VideoMergeService.highlightDuration(selected));
        try (FileChannel channel = FileChannel.open(pending.toPath(), StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Path metadata = directory.resolve(RecordConstant.RECORD_METADATA_DIRECTORY);
        FileStoreUtil.saveAtomically(metadata.resolve(TaskLocalFiles.EDITION).toFile(), new EditionAudit(job.contentContext(), ranked, title));
        reviewFiles.archiveAudits(work, metadata.resolve(TaskLocalFiles.REVIEW_AUDIT).toFile());
        Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        FileStoreUtil.forceDirectory(directory);
        return LocalHighlightTask.Outcome.DELIVERED;
    }

    /** 同一任务的成功平台不再执行上传，失败不触发重新下载或剪辑。 */
    private void publish(HighlightJob job, Path directory, File output) throws Exception {
        String title = MediaCmd.title(output);
        if (title.trim().isEmpty()) { throw new IOException("Approved media title is missing"); }
        boolean completed = true;
        PublicationPlan plan = job.getPublication();
        for (String platform : plan.getPlatforms()) {
            if (status(directory).isFinishPost(platform)) { continue; }
            UploadRequest request = new UploadRequest(directory.toString(), Collections.singletonList(output),
                    UploaderFactory.videoMetadata(platform, title, plan.getDescription(), plan.getTags(), plan.getLocation()), plan.getRenameSuffix(), job.getStreamerName());
            if (UploaderFactory.publish(platform, request) != UploaderFactory.PublicationResult.SUCCESS) { completed = false; }
        }
        if (!completed) { throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR, "Highlight publication incomplete"); }
    }

    /** 进度只能在首次接收时创建，读取失败不得重置成功平台。 */
    private FileStatusModel status(Path directory) throws IOException {
        FileStatusModel status = FileStatusModel.loadFromFile(directory.toString());
        if (status == null || status.getFinishedPlatforms() == null) {
            throw new IOException("Invalid local publication state");
        }
        return status;
    }
    @Getter
    @AllArgsConstructor
    private static final class EditionAudit {
        private final HighlightContentContext context;
        private final List<HighlightClipReview> selected;
        private final String title;
    }
}
