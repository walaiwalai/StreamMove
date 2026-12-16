package com.sh.engine.task.highlight;

import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.constant.RecordConstant;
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

/** Mac 本地任务目录与回执，剪辑和发布进度只保存在原 fileStatus.json。 */
@Component
@Slf4j
public class TaskLocalFiles {
    static final Path INPUT = Paths.get(RecordConstant.RECORD_METADATA_DIRECTORY, "input.json");
    static final Path PENDING_INPUT = INPUT.resolveSibling("input.pending.json");
    private static final long RETENTION_MILLIS = TimeUnit.DAYS.toMillis(1);
    @Value("${sh.video-save.path}/.highlight-tasks") private Path root;

    /** 同一批次的接管、编辑和清理共用录像根目录。 */
    Path directory(String jobId, String recordedAt) {
        return root.resolve(jobId).resolve(recordedAt);
    }

    /** 已接管输入的保留期限从不可变描述落盘算起，不因重试延长。 */
    public boolean expired(Path directory) throws IOException {
        Path accepted = directory.resolve(INPUT);
        return Files.isRegularFile(accepted) && System.currentTimeMillis() - Files.getLastModifiedTime(accepted).toMillis()
                >= RETENTION_MILLIS;
    }

    /** 成片及进度可靠提交之后精简可重建工作文件，恢复描述和发布记录留在原位置。 */
    public void compact(Path directory) throws IOException {
        Path base = root.toAbsolutePath().normalize();
        Path record = directory.toAbsolutePath().normalize();
        if (!record.startsWith(base) || record.equals(base) || Files.isSymbolicLink(record)) {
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
        if (!Files.isDirectory(root)) { return files; }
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
        if (!Files.isDirectory(root)) { return; }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (Files.isSymbolicLink(path) || !name.matches("[a-f0-9]{64}(\\.(done|receiving))?")) { continue; }
                String id = FilenameUtils.getBaseName(name);
                if (downloading.contains(id) || Files.exists(root.resolve(id + ".json")) || !oldEnough(path)) { continue; }
                if (name.contains(".")) {
                    Files.delete(path);
                } else {
                    FileUtils.deleteDirectory(path.toFile());
                    log.info("Expired local highlight directory deleted, jobId: {}", id);
                }
            }
        }
    }

    /** 按目录或回执文件的创建时间回收，不依赖内部进度是否可解析。 */
    private boolean oldEnough(Path job) throws IOException {
        long created = Files.readAttributes(job, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).creationTime().toMillis();
        return created > 0 && System.currentTimeMillis() - created >= RETENTION_MILLIS;
    }
}
