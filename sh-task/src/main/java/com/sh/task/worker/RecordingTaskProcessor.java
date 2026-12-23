package com.sh.task.worker;

import com.sh.task.model.RecordingTaskState;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.PublicationPlan;
import com.sh.common.uploader.UploadRequest;
import com.sh.common.uploader.PublicationService;
import com.sh.common.uploader.PublicationMetadata;
import com.sh.task.highlight.HighlightProcessor;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.sh.common.exception.*;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.utils.*;
import com.sh.common.constant.RecordingFiles;
import com.sh.task.highlight.HighlightVideoRenderer;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 整场录像下载、弹幕合成、精彩剪辑和发布。按场次进度恢复，已完成的步骤不重做。 */
@Component
@Slf4j
public class RecordingTaskProcessor {
    @Resource private RecordingDownloader downloader;
    @Resource private RecordingTaskStorage storage;
    @Resource private DanmakuRenderer danmakuRenderer;
    @Resource private HighlightProcessor highlights;
    @Resource private PublicationService publicationService;

    /** 只读取已接收的本地输入，素材丢失时记录本地终态。 */
    public RecordingTaskState process(RecordingTaskState task) throws Exception {
        Path directory = storage.directory(task);
        Path descriptor = storage.checkedDescriptor(directory, task);
        if (Files.notExists(descriptor)) {
            return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Accepted task descriptor was lost");
        }
        File output = directory.resolve(RecordingFiles.HL_VIDEO).toFile();
        boolean expired = storage.expired(descriptor);
        if (expired && !output.isFile()) {
            return task.finish(RecordingTaskState.Outcome.EXPIRED, "Local recording retention expired");
        }
        RecordingJob job;
        RecordingProgress status;
        try {
            job = JSON.parseObject(Files.readAllBytes(descriptor), RecordingJob.class);
            if (job == null) { throw new IOException("Empty recording descriptor"); }
            job.validate();
            if (!task.getJobId().equals(job.getJobId())
                    || !task.getRecordedAt().equals(job.getRecordedAt())
                    || !task.getStreamerName().equals(job.getStreamerName())) {
                return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Local descriptor identity mismatch");
            }
            if (Files.notExists(directory.resolve("fileStatus.json"))) {
                return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Accepted publication progress was lost");
            }
            status = status(directory);
        } catch (IOException | JSONException | IllegalArgumentException error) {
            if (!expired) { throw error; }
            return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Accepted local progress is unreadable");
        }
        List<String> platforms = job.getPublication().getPlatforms();
        // 最后一个平台成功后会清除失败时间，结果落盘前重启也要优先恢复已完成结果。
        if (!platforms.isEmpty() && status.getFinishedPlatforms().containsAll(platforms)) {
            return task.finish(RecordingTaskState.Outcome.PUBLISHED, "Publication completed");
        }
        long failedAt = status.getEarliestPostFailureTime(platforms);
        if (expired && failedAt <= 0) {
            return task.finish(RecordingTaskState.Outcome.EXPIRED, "Local recording retention expired");
        }
        if (failedAt > 0 && System.currentTimeMillis() - failedAt >= TimeUnit.HOURS.toMillis(job.getPublication().getFailedUploadHours())) {
            return task.finish(RecordingTaskState.Outcome.EXPIRED, "Publication retention expired");
        }
        return resume(task, job, directory, status);
    }

    /** 按已有插件和平台完成记录恢复，已生成成片时只重试未成功的发布。 */
    private RecordingTaskState resume(RecordingTaskState task, RecordingJob job, Path directory,
                                    RecordingProgress status) throws Exception {
        File output = directory.resolve(RecordingFiles.HL_VIDEO).toFile();
        String merge = RecordingJob.DANMAKU_PLUGIN;
        String plugin = job.getGame() == null ? null : job.getGame().getPlugin();
        boolean needsMerge = !job.getDanmakuTracks().isEmpty() && !status.isFinishedPlugin(merge);
        boolean needsEdit = plugin != null && !status.isFinishedPlugin(plugin);
        if ((needsMerge || needsEdit) && !validInputs(job, directory)) {
            return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Accepted local input was lost");
        }
        if (needsMerge) {
            long started = System.nanoTime();
            log.info("Danmaku rendering started, taskId: {}, streamer: {}", job.getJobId(), job.getStreamerName());
            danmakuRenderer.render(job, directory);
            status.finishPlugin(merge);
            status.writeSelfToFile(directory.toString());
            log.info("Danmaku rendering finished, taskId: {}, streamer: {}, executionMillis: {}",
                    job.getJobId(), job.getStreamerName(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
        if (job.getGame() == null) {
            return task.finish(RecordingTaskState.Outcome.DELIVERED, "Local danmaku recording completed");
        }
        if (status.isFinishedPlugin(plugin) && status.getMetaMap().containsKey(RecordingFiles.HL_VIDEO)
                && (!output.isFile() || output.length() == 0)) {
            return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Completed output was lost; no automatic rebuild");
        }
        if (needsEdit) {
            if (highlights.process(job, directory) == RecordingTaskState.Outcome.HEADLINE_REJECTED) {
                return task.finish(RecordingTaskState.Outcome.HEADLINE_REJECTED, "Headline rejected after review");
            }
            status = status(directory);
            if (Files.isRegularFile(directory.resolve(RecordingFiles.HL_VIDEO))) {
                status.getMetaMap().put(RecordingFiles.HL_VIDEO, new RecordingProgress.VideoMetaInfo());
            }
            status.finishPlugin(plugin);
            status.writeSelfToFile(directory.toString());
        }
        if (!output.isFile()) {
            return task.finish(RecordingTaskState.Outcome.NO_HIGHLIGHT, "No candidate passed evidence review");
        }
        try { storage.compact(directory); }
        catch (IOException error) { log.warn("Completed recording work cleanup deferred, jobId: {}", job.getJobId(), error); }
        boolean publishing = !job.getPublication().getPlatforms().isEmpty();
        if (publishing) { publish(job, directory, output); }
        return task.finish(publishing ? RecordingTaskState.Outcome.PUBLISHED : RecordingTaskState.Outcome.DELIVERED,
                publishing ? "Publication completed" : "Local deliverable retained without publication targets");
    }

    /** 下载校验后提交到主播场次目录，加工和发布只使用本地文件。 */
    public RecordingTaskState prepare(RecordingJob job) throws Exception {
        job.validate();
        RecordingTaskState task = RecordingTaskState.pending(job);
        Path record, directory, descriptor;
        try (MDC.MDCCloseable id = MDC.putCloseable(HttpFileDownloader.TASK_ID, job.getJobId());
             MDC.MDCCloseable streamer = MDC.putCloseable(HttpFileDownloader.STREAMER, job.getStreamerName())) {
            record = storage.directory(task);
            directory = Files.exists(record) ? record : storage.staging(task);
            log.info("Recording intake started, taskId: {}, streamer: {}, recordedAt: {}, game: {}, parts: {}, platforms: {}",
                    job.getJobId(), job.getStreamerName(), job.getRecordedAt(), job.getGame(), job.getVideos().size(),
                    job.getPublication().getPlatforms());
            descriptor = storage.checkedDescriptor(directory, task);
            if (!Files.isRegularFile(descriptor)) {
                if (directory.equals(record) || Files.exists(directory.resolve("fileStatus.json"))) {
                    throw new IOException("Recording directory already in use: " + directory);
                }
                for (RecordingJob.Asset asset : job.assets()) { asset.validateDownload(); }
                if (!downloadInputs(job, task)) {
                    return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Recording input is unavailable");
                }
            }
        } catch (IOException error) {
            // 目录准入和下载都可能受阻。只在尚未接收且授权全部过期时释放待办。
            long now = System.currentTimeMillis();
            boolean expired = job.assets().stream().allMatch(asset ->
                    asset.getDownloadExpiresAt() > 0 && asset.getDownloadExpiresAt() <= now);
            if (Thread.currentThread().isInterrupted() || !expired) { throw error; }
            log.warn("Expired recording intake failed, jobId: {}, errorType: {}", job.getJobId(), error.getClass().getName());
            return task.finish(RecordingTaskState.Outcome.EXPIRED, "Download window expired during local intake");
        }
        // 本地恢复和提交不受下载授权期限影响。
        job.clearDownloadAuthorization();
        if (Files.isRegularFile(descriptor)) {
            validateDescriptor(job, descriptor);
            if (!Files.isRegularFile(directory.resolve(RecordingFiles.HL_VIDEO)) && !validInputs(job, directory)) {
                return task.finish(RecordingTaskState.Outcome.INPUT_LOST, "Pending local input was lost");
            }
        } else {
            FileStoreUtil.saveAtomically(descriptor.toFile(), job);
        }
        File progress = directory.resolve("fileStatus.json").toFile();
        if (!progress.exists()) { FileStoreUtil.saveAtomically(progress, new RecordingProgress()); }
        if (!record.equals(directory)) {
            // 下载期间主播目录或场次可能改变，移动前重新检查路径和占用。
            if (Files.exists(storage.directory(task))) {
                throw new IOException("Recording directory already in use: " + record);
            }
            Files.createDirectories(record.getParent());
            Files.move(directory, record, StandardCopyOption.ATOMIC_MOVE);
            FileStoreUtil.forceDirectory(record.getParent());
        }
        return task;
    }

    /** 重复消息只允许引用同一个不可变输入，不能借 jobId 替换其他任务文件。 */
    private void validateDescriptor(RecordingJob job, Path descriptor) throws IOException {
        RecordingJob saved = JSON.parseObject(Files.readAllBytes(descriptor), RecordingJob.class);
        if (!job.equals(saved)) {
            throw new IOException("Job identity conflicts with durable local descriptor");
        }
    }

    /** 重复接收和开始加工时只核对本地文件，不能凭描述文件存在推断媒体仍完整。 */
    private boolean validInputs(RecordingJob job, Path directory) throws IOException {
        Path inputs = directory.resolve(".highlight-work/inputs");
        for (RecordingJob.Asset asset : job.assets()) {
            if (!RecordingDownloader.valid(asset, inputs.resolve(asset.getFilename()))) { return false; }
        }
        return true;
    }

    /** 仅首次接收允许下载；中断后由下载器复用已经校验的文件。 */
    private boolean downloadInputs(RecordingJob job, RecordingTaskState task) throws Exception {
        Path directory = storage.staging(task);
        Path inputs = directory.resolve(".highlight-work/inputs");
        long bytes = 0;
        for (RecordingJob.Asset asset : job.assets()) { bytes = Math.addExact(bytes, asset.getBytes()); }
        DiskSpaceGuard.start(directory, Math.multiplyExact(bytes, 3));
        for (RecordingJob.Asset asset : job.assets()) {
            DiskSpaceGuard.writing(directory);
            Path target = inputs.resolve(asset.getFilename());
            if (Files.isSymbolicLink(inputs) || Files.isSymbolicLink(target)
                    || Files.isSymbolicLink(inputs.resolve(asset.getFilename() + ".part"))) {
                throw new IOException("Refusing linked recording download: " + target);
            }
            long started = System.nanoTime();
            boolean ready = downloader.download(asset, target);
            log.info("Recording input checked, taskId: {}, streamer: {}, file: {}, expectedBytes: {}, ready: {}, executionMillis: {}",
                    job.getJobId(), job.getStreamerName(), asset.getFilename(), asset.getBytes(), ready,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (!ready) { return false; }
            storage.staging(task);
        }
        storage.checkedDescriptor(directory, task);
        return true;
    }

    /** 同一任务的成功平台不再执行上传，失败不触发重新下载或剪辑。 */
    private void publish(RecordingJob job, Path directory, File output) throws Exception {
        String title = HighlightVideoRenderer.title(output);
        if (title.trim().isEmpty()) { throw new IOException("Approved media title is missing"); }
        boolean completed = true;
        PublicationPlan plan = job.getPublication();
        for (String platform : plan.getPlatforms()) {
            if (status(directory).isFinishPost(platform)) { continue; }
            UploadRequest request = new UploadRequest(directory.toString(), Collections.singletonList(output),
                    PublicationMetadata.forPlatform(platform, title, plan.getDescription(), plan.getTags(), plan.getLocation()), plan.getRenameSuffix(), job.getStreamerName());
            long started = System.nanoTime();
            log.info("Highlight publication started, taskId: {}, streamer: {}, platform: {}",
                    job.getJobId(), job.getStreamerName(), platform);
            PublicationService.PublicationResult result = publicationService.publish(platform, request);
            log.info("Highlight publication finished, taskId: {}, streamer: {}, platform: {}, result: {}, executionMillis: {}",
                    job.getJobId(), job.getStreamerName(), platform, result, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (result != PublicationService.PublicationResult.SUCCESS) { completed = false; }
        }
        if (!completed) { throw new StreamMoveException(ErrorCode.POST_WORK_ERROR, "Highlight publication incomplete"); }
    }

    /** 进度只能在首次接收时创建，读取失败不得重置成功平台。 */
    private RecordingProgress status(Path directory) throws IOException {
        RecordingProgress status = RecordingProgress.loadFromFile(directory.toString());
        if (status == null || status.getFinishedPlatforms() == null) {
            throw new IOException("Invalid local publication state");
        }
        return status;
    }
}
