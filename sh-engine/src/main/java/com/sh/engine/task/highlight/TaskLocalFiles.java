package com.sh.engine.task.highlight;

import com.sh.config.configuration.TaskMode;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.constant.RecordConstant;
import com.sh.engine.constant.UploadPlatformEnum;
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

/** Mac 本地任务目录与索引，剪辑和发布进度只保存在原 fileStatus.json。 */
@Component
@TaskMode
@Slf4j
public class TaskLocalFiles {
    static final String EDITION = "edition.json";
    static final String REVIEW_AUDIT = "review-audit.zip";
    private static final String COVER_FILE = FilenameUtils.getBaseName(RecordConstant.HL_VIDEO) + "#1.jpg";
    private static final long RETENTION_MILLIS = TimeUnit.DAYS.toMillis(1);
    @Value("${sh.video-save.path}/.highlight-tasks") private Path root;

    /** 接收完成后沿用 driver 的主播和录制时间。 */
    Path directory(LocalHighlightTask task) throws IOException {
        task.validate(task.getJobId());
        String name = task.getStreamerName();
        if (name.trim().isEmpty() || name.startsWith(".") || name.contains("/") || name.contains("\\")) {
            throw new IllegalArgumentException("Invalid highlight recording directory name");
        }
        return checkedDirectory(root.getParent().resolve(name), task.getRecordedAt());
    }

    /** 尚未收齐的原片按任务隔离，继续复用原下载重试和过期回收。 */
    Path staging(LocalHighlightTask task) throws IOException {
        return checkedDirectory(root.resolve(task.getJobId()), task.getRecordedAt());
    }

    /** 索引与暂存目录必须属于本机，不能沿链接读写其他任务的进度。 */
    private void checkRoot() throws IOException {
        if (Files.isSymbolicLink(root)) { throw new IOException("Refusing linked task index: " + root); }
    }

    /** 下载、恢复和清理均不得沿链接进入其他场次或录像根目录以外。 */
    private Path checkedDirectory(Path parent, String recordedAt) throws IOException {
        checkRoot();
        Path record = parent.resolve(recordedAt);
        if (Files.isSymbolicLink(parent) || Files.isSymbolicLink(record)
                || Files.isSymbolicLink(record.resolve(RecordConstant.RECORD_METADATA_DIRECTORY))
                || Files.isSymbolicLink(record.resolve(".highlight-work"))) {
            throw new IOException("Refusing linked highlight recording directory: " + record);
        }
        if (Files.exists(parent) && !Files.isDirectory(parent)) {
            throw new IOException("Recording parent is not a directory: " + parent);
        }
        return record;
    }

    /** 接收或恢复前检查本场已有文件，避免素材、进度、成片或封面通过链接读写其他场次。 */
    Path checkedDescriptor(Path record, LocalHighlightTask task) throws IOException {
        Path input = descriptor(record, task);
        if (Files.isDirectory(record) && (record.startsWith(root) || Files.exists(input, LinkOption.NOFOLLOW_LINKS))) {
            try (Stream<Path> links = Files.find(record, Integer.MAX_VALUE, (file, attrs) -> attrs.isSymbolicLink())) {
                if (links.findAny().isPresent()) { throw new IOException("Refusing linked highlight content: " + record); }
            }
        }
        return input;
    }

    /** 用描述文件名标明场次归属，回收不依赖 JSON 内容完好。 */
    private Path descriptor(Path record, LocalHighlightTask task) {
        return record.resolve(RecordConstant.RECORD_METADATA_DIRECTORY).resolve(task.getJobId() + ".json");
    }

    /** 已接收输入的保留期限从不可变描述落盘算起，不因重试延长。 */
    boolean expired(Path accepted) throws IOException {
        return Files.isRegularFile(accepted) && System.currentTimeMillis() - Files.getLastModifiedTime(accepted).toMillis()
                >= RETENTION_MILLIS;
    }

    /** 成片及进度可靠提交之后精简可重建工作文件，恢复描述和发布记录留在原位置。 */
    public void compact(Path directory) throws IOException {
        Path base = root.getParent().toAbsolutePath().normalize();
        Path record = directory.toAbsolutePath().normalize();
        if (!record.startsWith(base) || record.equals(base) || Files.isSymbolicLink(record.getParent())
                || Files.isSymbolicLink(record)) {
            throw new IOException("Invalid local highlight cleanup path");
        }
        Path output = record.resolve(RecordConstant.HL_VIDEO);
        if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.size(output) <= 0) { return; }
        Path work = record.resolve(".highlight-work");
        if (Files.isSymbolicLink(work)) { throw new IOException("Refusing linked highlight work directory"); }
        if (Files.exists(work)) { FileUtils.deleteDirectory(work.toFile()); }
    }

    /** 索引独立于素材目录，临时写入文件不参与调度。 */
    List<Path> pending() throws IOException {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { return files; }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root, "*.json")) {
            for (Path path : entries) {
                if (path.getFileName().toString().matches("[a-f0-9]{64}\\.json")
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    String id = FilenameUtils.getBaseName(path.getFileName().toString());
                    if (Files.isRegularFile(root.resolve(id + ".done"), LinkOption.NOFOLLOW_LINKS)) {
                        Files.deleteIfExists(path);
                    }
                    else { files.add(path); }
                }
            }
        }
        return files;
    }

    /** 请求移除前崩溃或 driver 重发时，已接收的批次不能回源。 */
    boolean received(String id) throws IOException {
        checkRoot();
        return Files.isRegularFile(root.resolve(id + ".json"), LinkOption.NOFOLLOW_LINKS)
                || Files.isRegularFile(root.resolve(id + ".done"), LinkOption.NOFOLLOW_LINKS);
    }

    /** 原子写入本地索引，终态移出待处理列表并保留用于去重。 */
    void save(LocalHighlightTask task) throws IOException {
        String id = task.getJobId();
        task.validate(id);
        checkRoot();
        Path target = root.resolve(id + ".json");
        if (task.getOutcome() == null) {
            FileStoreUtil.saveAtomically(target.toFile(), task);
            return;
        }
        FileStoreUtil.saveAtomically(root.resolve(id + ".done").toFile(), task);
        if (Files.deleteIfExists(target)) {
            FileStoreUtil.forceDirectory(root);
        }
    }

    /** 跳过正在接收、精剪或重试的批次。清理无需读取插件和发布进度。 */
    public void cleanup(Set<String> downloading) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { return; }
        long cutoff = System.currentTimeMillis() - RETENTION_MILLIS;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (Files.isSymbolicLink(path) || !name.matches("[a-f0-9]{64}(\\.done)?")) { continue; }
                String id = FilenameUtils.getBaseName(name);
                if (downloading.contains(id) || Files.exists(root.resolve(id + ".json"))) { continue; }
                try {
                    cleanupEntry(path, id, cutoff);
                } catch (IOException | JSONException | IllegalArgumentException error) {
                    log.warn("Highlight cleanup deferred, jobId: {}, errorType: {}", id, error.getClass().getName());
                }
            }
        }
    }

    /** 批次目录只存临时下载。场次由本地索引定位，索引独立保留一天。 */
    private void cleanupEntry(Path path, String id, long cutoff) throws IOException {
        if (path.getFileName().toString().equals(id)) {
            if (oldEnough(path, cutoff)) { FileUtils.deleteDirectory(path.toFile()); }
            return;
        }
        LocalHighlightTask task = JSON.parseObject(Files.readAllBytes(path), LocalHighlightTask.class);
        if (task == null) { throw new IOException("Empty highlight task"); }
        task.validate(id);
        Path record = directory(task);
        Path input = descriptor(record, task);
        if (Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) {
            if (!oldEnough(record, cutoff)) { return; }
            removeRecording(record, input);
        }
        if (oldEnough(path, cutoff)) { Files.delete(path); }
    }

    /** 仅回收本任务产物，同目录的普通录像与其他场次不受影响。 */
    private void removeRecording(Path record, Path input) throws IOException {
        FileUtils.deleteDirectory(record.resolve(".highlight-work").toFile());
        Path danmaku = record.resolve(LocalDanmakuRenderer.OUTPUT);
        if (Files.isDirectory(danmaku, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> videos = Files.newDirectoryStream(danmaku, RecordConstant.DAMAKU_FILE_PREFIX + "P*.mp4")) {
                for (Path video : videos) { Files.delete(video); }
            }
            deleteIfEmpty(danmaku);
        }
        for (UploadPlatformEnum platform : UploadPlatformEnum.values()) {
            if (!UploadPlatformEnum.isHighlightOnly(platform.getType())) { continue; }
            Path cover = record.resolve(platform.getType() + "-cover");
            if (!Files.isDirectory(cover, LinkOption.NOFOLLOW_LINKS)) { continue; }
            Files.deleteIfExists(cover.resolve(COVER_FILE));
            deleteIfEmpty(cover);
        }
        Files.deleteIfExists(record.resolve(RecordConstant.HL_VIDEO));
        Files.deleteIfExists(record.resolve("fileStatus.json"));
        Files.deleteIfExists(input.resolveSibling(EDITION));
        Files.deleteIfExists(input.resolveSibling(REVIEW_AUDIT));
        Files.delete(input);
        deleteIfEmpty(input.getParent());
        deleteIfEmpty(record);
        log.info("Expired local highlight recording deleted, input: {}", input);
    }

    /** 只移除空目录，保留混放的普通录像、封面和其他元数据。 */
    private void deleteIfEmpty(Path directory) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            if (!entries.iterator().hasNext()) { Files.delete(directory); }
        }
    }

    /** 按目录或索引文件的创建时间回收，不依赖内部进度是否可解析。 */
    private boolean oldEnough(Path job, long cutoff) throws IOException {
        long created = Files.readAttributes(job, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).creationTime().toMillis();
        return created > 0 && created <= cutoff;
    }
}
