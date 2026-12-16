package com.sh.engine.task.highlight;

import com.sh.engine.constant.RecordConstant;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** task 本地目录最终回收；元数据视为不透明文件，不查询插件或主播配置。 */
@Component
@Slf4j
public class TaskLocalFiles {
    static final Path INPUT = Paths.get(RecordConstant.RECORD_METADATA_DIRECTORY, "input.json");
    static final Path PENDING_INPUT = INPUT.resolveSibling("input.pending.json");
    private static final long RETENTION_MILLIS = TimeUnit.DAYS.toMillis(1);
    @Value("${sh.video-save.path}/.highlight-tasks") private Path root;

    /** 同一批次的接管、编辑和清理共用录像根目录。 */
    Path directory(HighlightJob job) {
        return root.resolve(job.getJobId()).resolve(job.getRecordedAt());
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

    /** 活动 Stream 消息先由处理入口终结并回执；其余目录到期后整目录删除。 */
    public void cleanup(Set<String> activeJobs) throws IOException {
        Path directory = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(directory)) { return; }
        try (DirectoryStream<Path> jobs = Files.newDirectoryStream(directory)) {
            for (Path job : jobs) {
                String id = job.getFileName().toString();
                if (!id.matches("[a-f0-9]{64}") || activeJobs.contains(id) || Files.isSymbolicLink(job)) { continue; }
                if (oldEnough(job)) {
                    FileUtils.deleteDirectory(job.toFile());
                    log.info("Expired local highlight directory deleted, jobId: {}", id);
                }
            }
        }
    }

    /** 使用目录的创建时间作为最终兜底，不依赖状态或描述内容是否可解析。 */
    private boolean oldEnough(Path job) throws IOException {
        long created = Files.readAttributes(job, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).creationTime().toMillis();
        return created > 0 && System.currentTimeMillis() - created >= RETENTION_MILLIS;
    }
}
