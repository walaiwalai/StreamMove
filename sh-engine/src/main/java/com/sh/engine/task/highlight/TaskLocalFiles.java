package com.sh.engine.task.highlight;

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

/** Mac 本地任务目录与回执，剪辑和发布进度只保存在原 fileStatus.json。 */
@Component
@Slf4j
public class TaskLocalFiles {
    static final Path LEGACY_INPUT = Paths.get(RecordConstant.RECORD_METADATA_DIRECTORY, "input.json");
    static final String EDITION = "edition.json";
    static final String REVIEW_AUDIT = "review-audit.zip";
    private static final String COVER_FILE = FilenameUtils.getBaseName(RecordConstant.HL_VIDEO) + "#1.jpg";
    private static final long RETENTION_MILLIS = TimeUnit.DAYS.toMillis(1);
    @Value("${sh.video-save.path}/.highlight-tasks") private Path root;

    /** 接管完成后沿用 driver 的主播和录制时间。旧回执没有主播名，继续从原目录恢复。 */
    Path directory(HighlightReceipt receipt) throws IOException {
        receipt.validate(receipt.getJobId());
        String name = receipt.getStreamerName();
        if (name == null) { return staging(receipt); }
        if (name.trim().isEmpty() || name.startsWith(".") || name.contains("/") || name.contains("\\")) {
            throw new IOException("Invalid highlight recording directory name");
        }
        return checkedDirectory(root.getParent().resolve(name), receipt.getRecordedAt());
    }

    /** 尚未收齐的候选按任务隔离，继续复用原下载重试和过期回收。 */
    Path staging(HighlightReceipt receipt) throws IOException {
        return checkedDirectory(root.resolve(receipt.getJobId()), receipt.getRecordedAt());
    }

    /** 下载、恢复和清理均不得沿链接进入其他场次或录像根目录以外。 */
    private Path checkedDirectory(Path parent, String recordedAt) throws IOException {
        Path record = parent.resolve(recordedAt);
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(parent) || Files.isSymbolicLink(record)
                || Files.isSymbolicLink(record.resolve(RecordConstant.RECORD_METADATA_DIRECTORY))
                || Files.isSymbolicLink(record.resolve(".highlight-work"))) {
            throw new IOException("Refusing linked highlight recording directory: " + record);
        }
        return record;
    }

    /** 接管或恢复前检查本场已有文件，避免候选、进度、成片或封面通过链接读写其他场次。 */
    Path checkedDescriptor(Path record, HighlightReceipt receipt) throws IOException {
        Path input = descriptor(record, receipt);
        if (Files.isDirectory(record) && (record.startsWith(root) || Files.exists(input, LinkOption.NOFOLLOW_LINKS))) {
            try (Stream<Path> links = Files.find(record, Integer.MAX_VALUE, (file, attrs) -> attrs.isSymbolicLink())) {
                if (links.findAny().isPresent()) { throw new IOException("Refusing linked highlight content: " + record); }
            }
        }
        return input;
    }

    /** 用描述文件名标明场次归属，回收不依赖 JSON 内容完好。 */
    private Path descriptor(Path record, HighlightReceipt receipt) {
        return receipt.getStreamerName() == null ? record.resolve(LEGACY_INPUT)
                : record.resolve(RecordConstant.RECORD_METADATA_DIRECTORY).resolve(receipt.getJobId() + ".json");
    }

    /** 已接管输入的保留期限从不可变描述落盘算起，不因重试延长。 */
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

    /** 回执独立于素材目录，临时写入文件不参与调度。 */
    List<Path> pending() throws IOException {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { return files; }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root, "*.json")) {
            for (Path path : entries) {
                if (path.getFileName().toString().matches("[a-f0-9]{64}\\.json")
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    files.add(path);
                }
            }
        }
        return files;
    }

    /** 接管确认可能已送达，即使整个素材目录丢失也不能重新下载。 */
    Path intake(String id) {
        return root.resolve(id + ".receiving");
    }

    /** 请求移除前崩溃或 driver 重发时，已接管的批次不能回源。 */
    boolean received(String id) {
        return Files.exists(root.resolve(id + ".json")) || Files.exists(root.resolve(id + ".done"));
    }

    /** 确认成功后原子开放给精剪；终态覆盖同一份回执，重启只补发结果。 */
    void save(HighlightReceipt receipt) throws IOException {
        String id = receipt.getJobId();
        receipt.validate(id);
        Path target = root.resolve(id + ".json");
        if (receipt.getOutcome() == null) {
            Files.move(intake(id), target, StandardCopyOption.ATOMIC_MOVE);
            FileStoreUtil.forceDirectory(root);
        } else {
            FileStoreUtil.saveAtomically(target.toFile(), receipt);
            Files.deleteIfExists(intake(id));
        }
    }

    /** 已交付回执保留至本地回收，防止原请求在网络超时后重放。 */
    void sent(String id) throws IOException {
        Files.move(root.resolve(id + ".json"), root.resolve(id + ".done"), StandardCopyOption.ATOMIC_MOVE);
        FileStoreUtil.forceDirectory(root);
    }

    /** 跳过正在接收、精剪、重试或尚未回执的批次。清理无需读取插件和发布进度。 */
    public void cleanup(Set<String> downloading) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { return; }
        long cutoff = System.currentTimeMillis() - RETENTION_MILLIS;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (Files.isSymbolicLink(path) || !name.matches("[a-f0-9]{64}(\\.(done|receiving))?")) { continue; }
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

    /** 批次目录只存临时下载和旧任务。新场次由回执定位，回执自身独立保留一天。 */
    private void cleanupEntry(Path path, String id, long cutoff) throws IOException {
        if (path.getFileName().toString().equals(id)) {
            if (oldEnough(path, cutoff)) { FileUtils.deleteDirectory(path.toFile()); }
            return;
        }
        HighlightReceipt receipt = JSON.parseObject(Files.readAllBytes(path), HighlightReceipt.class);
        if (receipt == null) { throw new IOException("Empty highlight receipt"); }
        receipt.validate(id);
        if (receipt.getStreamerName() != null) {
            Path record = directory(receipt);
            Path input = descriptor(record, receipt);
            if (Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) {
                if (!oldEnough(record, cutoff)) { return; }
                removeRecording(record, input);
            }
        }
        if (oldEnough(path, cutoff)) { Files.delete(path); }
    }

    /** 仅回收本任务产物，同目录的普通录像与其他场次不受影响。 */
    private void removeRecording(Path record, Path input) throws IOException {
        FileUtils.deleteDirectory(record.resolve(".highlight-work").toFile());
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

    /** 按目录或回执文件的创建时间回收，不依赖内部进度是否可解析。 */
    private boolean oldEnough(Path job, long cutoff) throws IOException {
        long created = Files.readAttributes(job, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).creationTime().toMillis();
        return created > 0 && created <= cutoff;
    }
}
