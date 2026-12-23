package com.sh.task.worker;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.model.storage.RecordingProgress.RecordingStatus;
import com.sh.task.highlight.HighlightProcessor;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.sh.common.constant.RecordingFiles;
import com.sh.common.constant.UploadPlatform;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** 在主播场次目录内接收、恢复和清理录像，任务归属与进度只认 fileStatus.json。 */
@Component
@Slf4j
public class RecordingTaskStorage {
    private static final String COVER_FILE = FilenameUtils.getBaseName(RecordingFiles.HL_VIDEO) + "#1.jpg";
    static final long RETENTION_MILLIS = TimeUnit.DAYS.toMillis(1);
    private static final String PENDING_STATE = "\\.state-[0-9]+\\.pending";
    @Value("${sh.video-save.path}")
    private Path root;

    /** 只允许录像根目录下的主播名和录制时间两层路径。 */
    Path directory(RecordingJob job) throws IOException {
        String name = job.getStreamerName();
        if (name.trim().isEmpty() || name.startsWith(".") || name.contains("/") || name.contains("\\")
                || name.matches("(?s).*\\p{Cntrl}.*")) {
            throw new IllegalArgumentException("Invalid recording directory name");
        }
        Path parent = root.resolve(name);
        Path record = parent.resolve(job.getRecordedAt());
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(parent) || Files.isSymbolicLink(record)
                || Files.isSymbolicLink(record.resolve(RecordingProgress.FILE_NAME))) {
            throw new IOException("Refusing linked recording directory");
        }
        return record;
    }

    /** 不接管普通录像、其他任务或损坏的进度。仅忽略首次原子写入中断留下的临时文件。 */
    RecordingProgress begin(RecordingJob job) throws IOException {
        Path record = directory(job);
        RecordingProgress existing = Files.exists(record.resolve(RecordingProgress.FILE_NAME)) ? load(job) : null;
        if (existing != null && existing.getRecordingStatus() != RecordingStatus.DOWNLOADING) { return existing; }
        for (RecordingJob.Asset asset : job.assets()) { asset.validateDownload(); }
        if (existing != null) { return existing; }
        Files.createDirectories(record);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(record)) {
            for (Path entry : entries) {
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                        || !entry.getFileName().toString().matches(PENDING_STATE)) {
                    throw new IOException("Recording directory already in use");
                }
            }
        }
        // 下载器继续使用 Redis 原始授权，磁盘从第一笔写入起只保留无凭据快照。
        RecordingJob snapshot = JSON.parseObject(JSON.toJSONBytes(job), RecordingJob.class);
        snapshot.clearDownloadAuthorization();
        RecordingProgress status = new RecordingProgress();
        status.setRecordingJob(snapshot);
        status.setRecordingStatus(RecordingStatus.DOWNLOADING);
        status.writeSelfToFile(record.toString());
        return status;
    }

    /** 续传、加工和写回前核对同一场次及素材，下载地址更新不改变素材身份。 */
    RecordingProgress load(RecordingJob job) throws IOException {
        Path record = directory(job);
        RecordingProgress status = read(record);
        if (status == null || !job.equals(status.getRecordingJob())) {
            throw new IOException("Recording identity conflicts with local progress");
        }
        try (Stream<Path> links = Files.find(record, Integer.MAX_VALUE, (file, attrs) -> attrs.isSymbolicLink())) {
            if (links.findAny().isPresent()) { throw new IOException("Refusing linked recording content"); }
        } catch (UncheckedIOException error) {
            throw error.getCause();
        }
        return status;
    }

    /** 普通录像没有交付快照。损坏的本地状态不能被当作新的下载请求。 */
    private RecordingProgress read(Path record) throws IOException {
        Path file = record.resolve(RecordingProgress.FILE_NAME);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { return null; }
        try {
            RecordingProgress status = JSON.parseObject(Files.readAllBytes(file), RecordingProgress.class);
            if (status == null || status.getRecordingJob() == null) { return null; }
            RecordingJob job = status.getRecordingJob();
            job.validate();
            if (!directory(job).equals(record) || status.getRecordingStatus() == null
                    || status.getFinishedPlatforms() == null || status.getFinishedPlugins() == null
                    || status.getMetaMap() == null
                    || (status.getRecordingStatus() == RecordingStatus.READY && status.getAcceptedAt() == null)) {
                throw new IOException("Invalid local recording progress");
            }
            return status;
        } catch (JSONException | IllegalArgumentException error) {
            throw new IOException("Unreadable recording progress", error);
        }
    }

    /** 只扫描主播和场次两层。单个坏文件不能阻塞其他场次的恢复。 */
    private List<RecordingProgress> recordings() throws IOException {
        List<RecordingProgress> recordings = new ArrayList<>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { return recordings; }
        try (DirectoryStream<Path> streamers = Files.newDirectoryStream(root)) {
            for (Path streamer : streamers) {
                if (Files.isDirectory(streamer, LinkOption.NOFOLLOW_LINKS)) { collect(streamer, recordings); }
            }
        }
        return recordings;
    }

    /** 单个主播目录无法读取时，其他主播仍可恢复和清理。 */
    private void collect(Path streamer, List<RecordingProgress> recordings) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(streamer)) {
            for (Path record : entries) {
                if (!Files.isDirectory(record, LinkOption.NOFOLLOW_LINKS)) { continue; }
                try {
                    RecordingProgress status = read(record);
                    if (status != null) { recordings.add(status); }
                } catch (IOException error) {
                    log.warn("Skipping unreadable recording, directory: {}, errorType: {}", record, error.getClass().getName());
                }
            }
        } catch (IOException | DirectoryIteratorException error) {
            log.warn("Skipping unreadable streamer directory: {}, errorType: {}", streamer, error.getClass().getName());
        }
    }

    /** 只有整场输入已收齐且尚未结束的任务可加工。 */
    List<RecordingJob> pending() throws IOException {
        List<RecordingJob> jobs = new ArrayList<>();
        for (RecordingProgress status : recordings()) {
            if (status.getRecordingStatus() == RecordingStatus.READY) { jobs.add(status.getRecordingJob()); }
        }
        return jobs;
    }

    /** 有可投稿成片或已落盘的无精彩结果时释放输入。清理失败留给到期清理，不影响投稿。 */
    void compact(RecordingJob job) {
        try {
            RecordingProgress status = load(job);
            Path record = directory(job);
            Path output = record.resolve(RecordingFiles.HL_VIDEO);
            if (status.getRecordingStatus() != RecordingStatus.NO_HIGHLIGHT
                    && (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.size(output) == 0)) {
                return;
            }
            removeInputs(record, job);
        } catch (IOException error) {
            log.warn("Completed recording work cleanup deferred, jobId: {}", job.getJobId(), error);
        }
    }

    /** 只按已校验的素材清单清理，不能扫删同目录其他视频。 */
    private void removeInputs(Path record, RecordingJob job) throws IOException {
        for (RecordingJob.Asset asset : job.assets()) {
            Path input = record.resolve(asset.getFilename());
            if (RecordingDownloader.valid(asset, input)) { Files.delete(input); }
            Files.deleteIfExists(record.resolve(asset.getFilename() + ".part"));
        }
        FileUtils.deleteDirectory(record.resolve(".highlight-work").toFile());
    }

    /** Redis 待办和未完成加工都跳过。终态文件保留一天用于去重。 */
    void cleanup(Set<String> downloading) throws IOException {
        long cutoff = System.currentTimeMillis() - RETENTION_MILLIS;
        for (RecordingProgress status : recordings()) {
            RecordingJob job = status.getRecordingJob();
            if (downloading.contains(job.getJobId()) || status.getRecordingStatus() == RecordingStatus.READY) { continue; }
            try {
                Path record = directory(job);
                Path file = record.resolve(RecordingProgress.FILE_NAME);
                long created = Files.readAttributes(record, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        .creationTime().toMillis();
                boolean forget = Files.getLastModifiedTime(file).toMillis() <= cutoff;
                if (!forget && (created <= 0 || created > cutoff)) { continue; }
                load(job);
                removeRecording(record, job);
                if (forget) {
                    Files.delete(file);
                    deleteIfEmpty(record);
                    log.info("Expired local recording deleted, taskId: {}, directory: {}", job.getJobId(), record);
                }
            } catch (IOException error) {
                log.warn("Recording cleanup deferred, jobId: {}, errorType: {}", job.getJobId(), error.getClass().getName());
            }
        }
    }

    /** 媒体按场次目录期限清理，保留状态文件供重发去重。 */
    private void removeRecording(Path record, RecordingJob job) throws IOException {
        removeInputs(record, job);
        Path danmaku = record.resolve(DanmakuRenderer.OUTPUT);
        if (!job.getDanmakuTracks().isEmpty()) {
            for (RecordingJob.Asset video : job.getVideos()) {
                Files.deleteIfExists(danmaku.resolve(RecordingFiles.DAMAKU_FILE_PREFIX + video.getFilename()));
            }
        }
        deleteIfEmpty(danmaku);
        for (UploadPlatform platform : UploadPlatform.values()) {
            if (!UploadPlatform.isHighlightOnly(platform.getType())) { continue; }
            Path cover = record.resolve(platform.getType() + "-cover");
            if (!Files.isDirectory(cover, LinkOption.NOFOLLOW_LINKS)) { continue; }
            Files.deleteIfExists(cover.resolve(COVER_FILE));
            deleteIfEmpty(cover);
        }
        Files.deleteIfExists(record.resolve(RecordingFiles.HL_VIDEO));
        Path metadata = record.resolve(RecordingFiles.RECORD_METADATA_DIRECTORY);
        Files.deleteIfExists(metadata.resolve(HighlightProcessor.EDITION));
        Files.deleteIfExists(metadata.resolve(HighlightProcessor.REVIEW_AUDIT));
        deleteIfEmpty(metadata);
    }

    /** 保留混放的普通录像、封面和其他元数据。 */
    private void deleteIfEmpty(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { return; }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            if (!entries.iterator().hasNext()) { Files.delete(directory); }
        }
    }
}
