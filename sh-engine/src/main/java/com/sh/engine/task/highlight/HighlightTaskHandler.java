package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.sh.config.exception.*;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.config.utils.*;
import com.sh.engine.constant.RecordConstant;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.model.highlight.core.HighlightEvidence.InputMapping;
import com.sh.engine.model.highlight.VideoInterval;
import com.sh.engine.processor.plugin.highlight.*;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 单批候选接管、精剪和发布；所有重试进度沿用 FileStatus。 */
@Component
@Slf4j
public class HighlightTaskHandler {
    @Resource private CandidateDownloader downloader;
    @Resource private HighlightTaskQueue queue;
    @Resource private TaskLocalFiles localFiles;
    @Resource private LocalHighlightReviewer reviewer;
    @Resource private HighlightHeadlineWriter headlineWriter;
    @Resource private HighlightReviewCheckpoint reviewFiles;
    @Resource private HighlightAdvertisementMaskDetector maskDetector;
    @Resource private VideoMergeService videoMergeService;

    /** 只读取已接管的本地输入，素材目录丢失时仍可凭独立回执报告结果。 */
    public HighlightReceipt handle(HighlightReceipt task) throws Exception {
        Path directory = localFiles.directory(task);
        Path descriptor = localFiles.checkedDescriptor(directory, task);
        if (Files.notExists(descriptor)) {
            return task.finish(HighlightReceipt.Outcome.INPUT_LOST, "Accepted task descriptor was lost");
        }
        File output = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        boolean expired = localFiles.expired(descriptor);
        if (expired && !output.isFile()) {
            return task.finish(HighlightReceipt.Outcome.EXPIRED, "Local review retention expired");
        }
        HighlightJob job;
        FileStatusModel status;
        try {
            job = JSON.parseObject(Files.readAllBytes(descriptor), HighlightJob.class);
            if (job == null) { throw new IOException("Empty highlight descriptor"); }
            job.validate();
            if (!task.getJobId().equals(job.getJobId()) || !task.getProducerId().equals(job.getProducerId())
                    || !task.getRecordedAt().equals(job.getRecordedAt())
                    || (task.getStreamerName() != null && !task.getStreamerName().equals(job.getStreamerName()))) {
                return task.finish(HighlightReceipt.Outcome.INPUT_LOST, "Local descriptor identity mismatch");
            }
            if (Files.notExists(directory.resolve("fileStatus.json"))) {
                return task.finish(HighlightReceipt.Outcome.INPUT_LOST, "Accepted publication progress was lost");
            }
            status = status(directory);
        } catch (IOException | JSONException | IllegalArgumentException error) {
            if (!expired) { throw error; }
            return task.finish(HighlightReceipt.Outcome.INPUT_LOST, "Accepted local progress is unreadable");
        }
        List<String> platforms = job.getPublication().getPlatforms();
        // 最后一个平台成功后会清除失败时间，回执落盘前重启也要优先恢复已完成结果。
        if (!platforms.isEmpty() && status.getFinishedPlatforms().containsAll(platforms)) {
            return task.finish(HighlightReceipt.Outcome.PUBLISHED, "Publication completed");
        }
        long failedAt = status.getEarliestPostFailureTime(platforms);
        if (expired && failedAt <= 0) {
            return task.finish(HighlightReceipt.Outcome.EXPIRED, "Local review retention expired");
        }
        if (failedAt > 0 && System.currentTimeMillis() - failedAt >= TimeUnit.HOURS.toMillis(job.getPublication().getFailedUploadHours())) {
            return task.finish(HighlightReceipt.Outcome.EXPIRED, "Publication retention expired");
        }
        return resume(task, job, directory, status);
    }

    /** 按已有插件和平台完成记录恢复，已生成成片时只重试未成功的发布。 */
    private HighlightReceipt resume(HighlightReceipt task, HighlightJob job, Path directory,
                                    FileStatusModel status) throws Exception {
        File output = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        String plugin = job.getGame().getPlugin();
        if (status.isFinishedPlugin(plugin) && status.getMetaMap().containsKey(RecordConstant.HL_VIDEO)
                && (!output.isFile() || output.length() == 0)) {
            return task.finish(HighlightReceipt.Outcome.INPUT_LOST, "Completed output was lost; no automatic rebuild");
        }
        if (!status.isFinishedPlugin(plugin)) {
            if (!validInputs(job, directory)) {
                return task.finish(HighlightReceipt.Outcome.INPUT_LOST, "Accepted local input was lost");
            }
            if (edit(job, directory) == HighlightReceipt.Outcome.HEADLINE_REJECTED) {
                return task.finish(HighlightReceipt.Outcome.HEADLINE_REJECTED, "Headline rejected after review");
            }
            status = status(directory);
            if (Files.isRegularFile(directory.resolve(RecordConstant.HL_VIDEO))) {
                status.getMetaMap().put(RecordConstant.HL_VIDEO, new FileStatusModel.VideoMetaInfo());
            }
            status.finishPlugin(plugin);
            status.writeSelfToFile(directory.toString());
        }
        if (!output.isFile()) {
            return task.finish(HighlightReceipt.Outcome.NO_HIGHLIGHT, "No candidate passed evidence review");
        }
        try { localFiles.compact(directory); }
        catch (IOException error) { log.warn("Completed highlight work cleanup deferred, jobId: {}", job.getJobId(), error); }
        boolean publishing = !job.getPublication().getPlatforms().isEmpty();
        if (publishing) { publish(job, directory, output); }
        return task.finish(publishing ? HighlightReceipt.Outcome.PUBLISHED : HighlightReceipt.Outcome.DELIVERED,
                publishing ? "Publication completed" : "Local deliverable retained without publication targets");
    }

    /** 接管入口只下载、可靠落盘及发送接管确认；不等待审片、编码或发布。 */
    public HighlightReceipt prepare(HighlightJob job) throws Exception {
        job.validate();
        HighlightReceipt receipt = HighlightReceipt.pending(job);
        Path intake = localFiles.intake(job.getJobId());
        Path record = localFiles.directory(receipt);
        Path directory = Files.exists(record) ? record : localFiles.staging(receipt);
        Path descriptor = localFiles.checkedDescriptor(directory, receipt);
        Path legacy = directory.resolve(TaskLocalFiles.LEGACY_INPUT);
        Path saved = !directory.equals(record) && Files.isRegularFile(legacy) ? legacy : descriptor;
        if (Files.isRegularFile(saved)) {
            validateDescriptor(job, saved);
            if (saved.equals(legacy)) { Files.move(legacy, descriptor); }
            if (!Files.isRegularFile(directory.resolve(RecordConstant.HL_VIDEO)) && !validInputs(job, directory)) {
                return receipt.finish(HighlightReceipt.Outcome.INPUT_LOST, "Pending local input was lost");
            }
        } else {
            // 暂存仍在时，同名场次只表示提交受阻，不能把待接管素材判为丢失。
            if (directory.equals(record) && (!Files.exists(intake) || Files.exists(localFiles.staging(receipt)))) {
                throw new IOException("Recording directory already in use: " + directory);
            }
            if (Files.exists(intake) || Files.exists(directory.resolve("fileStatus.json"))) {
                return receipt.finish(HighlightReceipt.Outcome.INPUT_LOST, "Accepted task descriptor was lost");
            }
            for (HighlightJob.Asset asset : job.assets()) { asset.validateDownload(); }
            if (!downloadInputs(job, receipt)) {
                return receipt.finish(HighlightReceipt.Outcome.INPUT_LOST, "Candidate input is unavailable");
            }
        }
        // 确认前先可靠保存去签名描述和进度，重试沿用同一份素材。
        job.clearDownloadAuthorization();
        if (!Files.isRegularFile(descriptor)) { FileStoreUtil.saveAtomically(descriptor.toFile(), job); }
        File progress = directory.resolve("fileStatus.json").toFile();
        if (!progress.exists()) { FileStoreUtil.saveAtomically(progress, new FileStatusModel()); }
        FileStoreUtil.saveAtomically(intake.toFile(), receipt);
        if (!record.equals(directory)) {
            // 下载期间主播目录或场次可能改变，移动前重新检查路径和占用。
            if (Files.exists(localFiles.directory(receipt))) {
                throw new IOException("Recording directory already in use: " + record);
            }
            Files.createDirectories(record.getParent());
            Files.move(directory, record, StandardCopyOption.ATOMIC_MOVE);
            FileStoreUtil.forceDirectory(record.getParent());
        }
        queue.confirmTakeover(job);
        return receipt;
    }

    /** 重复消息只允许引用同一个不可变输入，不能借 jobId 替换其他任务文件。 */
    private void validateDescriptor(HighlightJob job, Path descriptor) throws IOException {
        HighlightJob saved = JSON.parseObject(Files.readAllBytes(descriptor), HighlightJob.class);
        if (!job.equals(saved)) {
            throw new IOException("Job identity conflicts with durable local descriptor");
        }
    }

    /** 重发确认和开始精剪时只核对本地文件，不能凭描述文件存在推断媒体仍完整。 */
    private boolean validInputs(HighlightJob job, Path directory) throws IOException {
        Path inputs = directory.resolve(".highlight-work/inputs");
        for (HighlightJob.Asset asset : job.assets()) {
            if (!CandidateDownloader.valid(asset, inputs.resolve(asset.getFilename()))) { return false; }
        }
        return true;
    }

    /** 仅首次接管允许下载；中断后由下载器复用已经校验的文件。 */
    private boolean downloadInputs(HighlightJob job, HighlightReceipt receipt) throws Exception {
        Path directory = localFiles.staging(receipt);
        Path inputs = directory.resolve(".highlight-work/inputs");
        long bytes = 0;
        for (HighlightJob.Asset asset : job.assets()) { bytes = Math.addExact(bytes, asset.getBytes()); }
        DiskSpaceGuard.start(directory, Math.multiplyExact(bytes, 3));
        boolean mixed = job.assets().stream().anyMatch(HighlightJob.Asset::viaUpos);
        for (HighlightJob.Asset asset : job.assets()) {
            DiskSpaceGuard.writing(directory);
            Path target = inputs.resolve(asset.getFilename());
            if (Files.isSymbolicLink(inputs) || Files.isSymbolicLink(target)
                    || Files.isSymbolicLink(inputs.resolve(asset.getFilename() + ".part"))) {
                throw new IOException("Refusing linked candidate download: " + target);
            }
            if (asset.getDownloadExpiresAt() <= System.currentTimeMillis() && !CandidateDownloader.valid(asset, target)) {
                if (mixed) { queue.refreshAsset(job, asset); }
                queue.renewDownloads(job);
            }
            boolean downloaded = downloader.download(asset, target);
            // 下载期间暂存路径可能改变，逐项只检查路径，收齐后再核对整个目录。
            localFiles.staging(receipt);
            if (downloaded) { continue; }
            boolean expired = asset.getDownloadExpiresAt() <= System.currentTimeMillis();
            if (asset.viaUpos() || (expired && mixed)) { queue.refreshAsset(job, asset); }
            if (!expired) { return false; }
            queue.renewDownloads(job);
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Candidate authorization renewed; retry download");
        }
        localFiles.checkedDescriptor(directory, receipt);
        for (HighlightJob.Candidate candidate : job.getCandidates()) {
            MediaCmd.validateClip(inputs.resolve(candidate.getVideo().getFilename()).toFile(), candidate.getDuration());
        }
        return true;
    }

    /** 按游戏复核候选，合格素材沿原合成器生成一个原子提交的成片。 */
    private HighlightReceipt.Outcome edit(HighlightJob job, Path directory) throws Exception {
        File target = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        if (target.isFile()) { return HighlightReceipt.Outcome.DELIVERED; }
        File work = directory.resolve(".highlight-work").toFile();
        List<HighlightClipReview> reviewed = new ArrayList<>();
        RemoteHighlightRules rules = RemoteHighlightRules.forGame(job.getGame(), job.getGamePlayerName());
        List<HighlightEvidence.ChatLine> chat = Collections.emptyList();
        if (job.getDanmaku() != null) {
            Path file = directory.resolve(".highlight-work/inputs").resolve(job.getDanmaku().getFilename());
            chat = JSON.parseArray(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), HighlightEvidence.ChatLine.class);
        }
        for (HighlightJob.Candidate candidate : job.getCandidates()) {
            File video = new File(work, "inputs/" + candidate.getVideo().getFilename());
            InputMapping mapping = LocalHighlightReviewer.input(video, candidate, chat, job.getJobId());
            reviewed.addAll(reviewer.review(mapping, work, rules, job.contentContext()));
        }
        List<HighlightClipReview> ranked = reviewer.select(reviewed, work, job.getReviewPolicy(), job.contentContext());
        return render(job, directory, ranked);
    }

    /** 封面和媒体内标题使用同一份事实文案，标题与音视频一起校验并原子提交。 */
    private HighlightReceipt.Outcome render(HighlightJob job, Path directory, List<HighlightClipReview> ranked) throws Exception {
        File work = directory.resolve(".highlight-work").toFile();
        File target = directory.resolve(RecordConstant.HL_VIDEO).toFile();
        List<VideoInterval> selected = new ArrayList<>();
        for (HighlightClipReview clip : ranked) { selected.addAll(clip.getOutputIntervals()); }
        if (selected.isEmpty()) { return HighlightReceipt.Outcome.NO_HIGHLIGHT; }
        DiskSpaceGuard.writing(directory);
        HighlightHeadlineWriter.Headline headline = headlineWriter.write(job.contentContext(), ranked, work);
        if (headline.getOrigin() == HighlightHeadlineWriter.Origin.DRAFT_REJECTED) {
            return HighlightReceipt.Outcome.HEADLINE_REJECTED;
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
        return HighlightReceipt.Outcome.DELIVERED;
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

    /** 进度只能在首次接管时创建，读取失败不得重置成功平台。 */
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
