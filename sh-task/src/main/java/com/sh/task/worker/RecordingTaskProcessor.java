package com.sh.task.worker;

import com.sh.common.model.storage.RecordingProgress.RecordingStatus;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.delivery.PublicationPlan;
import com.sh.common.uploader.UploadRequest;
import com.sh.common.uploader.PublicationService;
import com.sh.common.uploader.PublicationMetadata;
import com.sh.task.highlight.HighlightProcessor;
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

    /** 同一场次只从已收齐的进度恢复。平台可能已单独写回结果，结束时重新读取再落盘。 */
    public RecordingStatus process(RecordingJob job) throws Exception {
        RecordingProgress status = storage.load(job);
        if (status.getRecordingStatus() != RecordingStatus.READY) { return status.getRecordingStatus(); }
        Path directory = storage.directory(job);
        RecordingStatus outcome = resume(job, directory, status);
        RecordingProgress latest = storage.load(job);
        latest.setRecordingStatus(outcome);
        latest.writeSelfToFile(directory.toString());
        return outcome;
    }

    /** 已完成平台不重投，未完成平台从首次失败计时；没有投稿失败的任务按接收时间过期。 */
    private RecordingStatus resume(RecordingJob job, Path directory, RecordingProgress status) throws Exception {
        List<String> platforms = job.getPublication().getPlatforms();
        if (!platforms.isEmpty() && status.getFinishedPlatforms().containsAll(platforms)) {
            return RecordingStatus.PUBLISHED;
        }
        long failedAt = status.getEarliestPostFailureTime(platforms);
        long now = System.currentTimeMillis();
        if (failedAt > 0 && now - failedAt >= TimeUnit.HOURS.toMillis(job.getPublication().getFailedUploadHours())) {
            return RecordingStatus.EXPIRED;
        }
        if (failedAt <= 0 && now - status.getAcceptedAt() >= RecordingTaskStorage.RETENTION_MILLIS) {
            return RecordingStatus.EXPIRED;
        }
        return processMedia(job, directory, status);
    }

    /** 依据持久化插件进度恢复弹幕、精彩剪辑和投稿。 */
    private RecordingStatus processMedia(RecordingJob job, Path directory, RecordingProgress status) throws Exception {
        File output = directory.resolve(RecordingFiles.HL_VIDEO).toFile();
        String merge = RecordingJob.DANMAKU_PLUGIN;
        String plugin = job.getGame() == null ? null : job.getGame().getPlugin();
        boolean needsMerge = !job.getDanmakuTracks().isEmpty() && !status.isFinishedPlugin(merge);
        boolean needsEdit = plugin != null && !status.isFinishedPlugin(plugin);
        if ((needsMerge || needsEdit) && !validInputs(job, directory)) {
            return RecordingStatus.INPUT_LOST;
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
            return RecordingStatus.DELIVERED;
        }
        if (status.isFinishedPlugin(plugin) && status.getMetaMap().containsKey(RecordingFiles.HL_VIDEO)
                && (!output.isFile() || output.length() == 0)) {
            return RecordingStatus.INPUT_LOST;
        }
        if (needsEdit) {
            if (highlights.process(job, directory) == RecordingStatus.HEADLINE_REJECTED) {
                return RecordingStatus.HEADLINE_REJECTED;
            }
            status = storage.load(job);
            if (Files.isRegularFile(directory.resolve(RecordingFiles.HL_VIDEO))) {
                status.getMetaMap().put(RecordingFiles.HL_VIDEO, new RecordingProgress.VideoMetaInfo());
            }
            status.finishPlugin(plugin);
            status.writeSelfToFile(directory.toString());
        }
        if (!output.isFile()) {
            return RecordingStatus.NO_HIGHLIGHT;
        }
        try { storage.compact(job); }
        catch (IOException error) { log.warn("Completed recording work cleanup deferred, jobId: {}", job.getJobId(), error); }
        boolean publishing = !job.getPublication().getPlatforms().isEmpty();
        if (publishing) { publish(job, directory, output); }
        return publishing ? RecordingStatus.PUBLISHED : RecordingStatus.DELIVERED;
    }

    /** 先登记场次归属，再下载。只有本地状态写入成功后调度器才移除 Redis 待办。 */
    public RecordingStatus prepare(RecordingJob job) throws Exception {
        job.validate();
        RecordingProgress status = null;
        RecordingStatus result;
        try (MDC.MDCCloseable id = MDC.putCloseable(HttpFileDownloader.TASK_ID, job.getJobId());
             MDC.MDCCloseable streamer = MDC.putCloseable(HttpFileDownloader.STREAMER, job.getStreamerName())) {
            status = storage.begin(job);
            if (status.getRecordingStatus() != RecordingStatus.DOWNLOADING) { return status.getRecordingStatus(); }
            log.info("Recording intake started, taskId: {}, streamer: {}, recordedAt: {}, game: {}, parts: {}, platforms: {}",
                    job.getJobId(), job.getStreamerName(), job.getRecordedAt(), job.getGame(), job.getVideos().size(),
                    job.getPublication().getPlatforms());
            result = downloadInputs(job, storage.directory(job)) ? RecordingStatus.READY : RecordingStatus.INPUT_LOST;
        } catch (IOException error) {
            // 外部目录被占用时不得写入本地标记，授权全部过期后仅释放队列容量。
            long now = System.currentTimeMillis();
            boolean expired = job.assets().stream().allMatch(asset ->
                    asset.getDownloadExpiresAt() > 0 && asset.getDownloadExpiresAt() <= now);
            if (Thread.currentThread().isInterrupted() || !expired) { throw error; }
            log.warn("Expired recording intake failed, jobId: {}, errorType: {}", job.getJobId(), error.getClass().getName());
            if (status == null) { return RecordingStatus.EXPIRED; }
            result = RecordingStatus.EXPIRED;
        }
        status = storage.load(job);
        if (result == RecordingStatus.READY) { status.setAcceptedAt(System.currentTimeMillis()); }
        status.setRecordingStatus(result);
        status.writeSelfToFile(storage.directory(job).toString());
        return result;
    }

    /** 加工前只核对本地文件，不能凭进度推断媒体仍完整。 */
    private boolean validInputs(RecordingJob job, Path directory) throws IOException {
        for (RecordingJob.Asset asset : job.assets()) {
            if (!RecordingDownloader.valid(asset, directory.resolve(asset.getFilename()))) { return false; }
        }
        return true;
    }

    /** 仅首次接收允许下载；中断后由下载器复用已经校验的文件。 */
    private boolean downloadInputs(RecordingJob job, Path directory) throws IOException {
        long bytes = 0;
        for (RecordingJob.Asset asset : job.assets()) { bytes = Math.addExact(bytes, asset.getBytes()); }
        DiskSpaceGuard.start(directory, Math.multiplyExact(bytes, 3));
        for (RecordingJob.Asset asset : job.assets()) {
            DiskSpaceGuard.writing(directory);
            Path target = directory.resolve(asset.getFilename());
            if (Files.isSymbolicLink(target)
                    || Files.isSymbolicLink(directory.resolve(asset.getFilename() + ".part"))) {
                throw new IOException("Refusing linked recording download: " + target);
            }
            long started = System.nanoTime();
            boolean ready = downloader.download(asset, target);
            log.info("Recording input checked, taskId: {}, streamer: {}, file: {}, expectedBytes: {}, ready: {}, executionMillis: {}",
                    job.getJobId(), job.getStreamerName(), asset.getFilename(), asset.getBytes(), ready,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (!ready) { return false; }
            storage.directory(job);
        }
        return true;
    }

    /** 同一任务的成功平台不再执行上传，失败不触发重新下载或剪辑。 */
    private void publish(RecordingJob job, Path directory, File output) throws Exception {
        String title = HighlightVideoRenderer.title(output);
        if (title.trim().isEmpty()) { throw new IOException("Approved media title is missing"); }
        boolean completed = true;
        PublicationPlan plan = job.getPublication();
        for (String platform : plan.getPlatforms()) {
            if (storage.load(job).isFinishPost(platform)) { continue; }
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
}
