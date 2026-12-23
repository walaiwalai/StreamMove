package com.sh.task.worker;

import com.sh.common.delivery.RecordingJob;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.model.storage.RecordingProgress.RecordingStatus;
import com.sh.common.utils.FileStoreUtil;
import org.apache.commons.io.IOUtils;
import org.junit.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.zip.ZipFile;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import com.sh.task.highlight.HighlightReviewCheckpoint;
import static org.junit.Assert.*;

public class RecordingTaskStorageTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    @Test public void derivesTheSameTaskDirectoryFromTheRecordingRoot() throws Exception {
        Path recordings = temp.newFolder("recordings").toPath();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture",
                    Collections.singletonMap("sh.video-save.path", recordings.toString())));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role",
                    Collections.singletonMap("streammove.mode", "task")));
            context.register(RecordingTaskStorage.class);
            context.refresh();
            RecordingJob job = new RecordingJob();
            job.setJobId(String.join("", Collections.nCopies(64, "a")));
            job.setStreamerName("示例主播（测试）");
            job.setCreatorName("公开昵称");
            job.setRecordedAt("2026-12-12-10-00-00");
            assertEquals(recordings.resolve("示例主播（测试）/2026-12-12-10-00-00"),
                    context.getBean(RecordingTaskStorage.class).directory(job));
        }
    }

    @Test public void interruptedInitialWriteDoesNotBlockIntakeOrAdoptUnrelatedFiles() throws Exception {
        RecordingTaskStorage files = storage(temp.getRoot().toPath());
        RecordingJob job = RecordingTaskFixture.job();
        Path record = Files.createDirectories(files.directory(job));
        Path pending = Files.createTempFile(record, ".state-", ".pending");
        Path other = Files.write(record.resolve(".state-other.pending"), new byte[]{1});
        try { files.begin(job); fail("Unrelated file ignored"); }
        catch (IOException expected) { assertArrayEquals(new byte[]{1}, Files.readAllBytes(other)); }
        Files.delete(other);
        assertEquals(RecordingStatus.DOWNLOADING, files.begin(job).getRecordingStatus());
        assertTrue(Files.isRegularFile(pending));
    }

    @Test public void unreadableSiblingCannotBlockRecoveryOrCleanup() throws Exception {
        Path root = temp.getRoot().toPath();
        Assume.assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        RecordingTaskStorage files = storage(root);
        RecordingJob job = RecordingTaskFixture.job();
        RecordingProgress status = files.begin(job);
        Path record = files.directory(job);
        status.setAcceptedAt(System.currentTimeMillis());
        status.setRecordingStatus(RecordingStatus.READY);
        status.writeSelfToFile(record.toString());
        Path sibling = Files.createDirectory(root.resolve("unreadable"));
        RecordingJob other = RecordingTaskFixture.job();
        other.setStreamerName("other");
        other.setJobId(String.format("%064x", 2));
        files.begin(other);
        Path otherState = files.directory(other).resolve(RecordingProgress.FILE_NAME);
        Files.setLastModifiedTime(otherState, FileTime.fromMillis(1));
        Path blocked = Files.createDirectory(files.directory(other).resolve("blocked"));
        try {
            Files.setPosixFilePermissions(sibling, Collections.emptySet());
            Files.setPosixFilePermissions(blocked, Collections.emptySet());
            Assume.assumeFalse(Files.isReadable(blocked));
            assertEquals(Collections.singletonList(job), files.pending());
            status.setRecordingStatus(RecordingStatus.EXPIRED);
            status.writeSelfToFile(record.toString());
            Files.setLastModifiedTime(record.resolve(RecordingProgress.FILE_NAME), FileTime.fromMillis(1));
            files.cleanup(Collections.emptySet());
            assertFalse(Files.exists(record));
            assertTrue(Files.isRegularFile(otherState));
        } finally {
            Files.setPosixFilePermissions(sibling, PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    private RecordingTaskStorage storage(Path root) throws Exception {
        RecordingTaskStorage files = new RecordingTaskStorage();
        Field path = RecordingTaskStorage.class.getDeclaredField("root");
        path.setAccessible(true);
        path.set(files, root);
        return files;
    }

    @Test public void legacyHeadlineRejectionStaysTerminalAfterRestartAndRedelivery() throws Exception {
        Path root = temp.newFolder("tasks").toPath();
        RecordingTaskStorage files = storage(root);
        RecordingJob job = RecordingTaskFixture.job();
        RecordingProgress status = files.begin(job);
        status.setRecordingStatus(RecordingStatus.HEADLINE_REJECTED);
        status.writeSelfToFile(files.directory(job).toString());
        RecordingTaskStorage restarted = storage(root);
        assertEquals(RecordingStatus.HEADLINE_REJECTED, restarted.begin(job).getRecordingStatus());
        assertTrue(restarted.pending().isEmpty());
    }

    @Test public void confirmedNoHighlightReleasesOnlyDownloadedInputsAndWork() throws Exception {
        RecordingTaskStorage files = storage(temp.newFolder("tasks").toPath());
        RecordingJob job = RecordingTaskFixture.job();
        Path source = Files.write(temp.newFile().toPath(), new byte[]{1});
        job.getVideos().get(0).setSha256(FileStoreUtil.sha256(source.toFile()));
        RecordingProgress status = files.begin(job);
        Path record = files.directory(job);
        Path video = Files.copy(source, record.resolve("P01.mp4"));
        Path work = Files.createDirectory(record.resolve(".highlight-work"));
        Path rendered = Files.copy(source, Files.createDirectory(record.resolve("danmaku")).resolve("带弹幕-P01.mp4"));
        Path unrelated = Files.copy(source, record.resolve("other.mp4"));
        status.setAcceptedAt(System.currentTimeMillis());
        status.setRecordingStatus(RecordingStatus.READY);
        status.writeSelfToFile(record.toString());
        files.compact(job);
        assertTrue(Files.exists(video));
        assertTrue(Files.exists(work));

        status.finishPlugin(job.getGame().getPlugin());
        status.setRecordingStatus(RecordingStatus.NO_HIGHLIGHT);
        status.writeSelfToFile(record.toString());
        files.compact(job);
        files.compact(job);
        assertFalse(Files.exists(video));
        assertFalse(Files.exists(work));
        assertTrue(Files.isRegularFile(rendered));
        assertTrue(Files.isRegularFile(unrelated));
        assertEquals(RecordingStatus.NO_HIGHLIGHT, files.load(job).getRecordingStatus());
    }

    @Test public void compactionRequiresDeliverableAndPreservesPublicationProgress() throws Exception {
        Path root = temp.newFolder("tasks").toPath();
        RecordingTaskStorage files = storage(root);
        RecordingJob job = RecordingTaskFixture.job();
        Path source = Files.write(temp.newFile().toPath(), new byte[]{1});
        job.getVideos().get(0).setSha256(FileStoreUtil.sha256(source.toFile()));
        files.begin(job);
        Path record = files.directory(job);
        Files.copy(source, record.resolve("P01.mp4"));
        Files.createDirectories(record.resolve(".record-meta"));
        files.compact(job);
        assertTrue(Files.exists(record.resolve("P01.mp4")));
        Files.createDirectories(record.resolve(".highlight-work/headline"));
        Files.write(record.resolve(".highlight-work/headline/final.json"), "{\"origin\":\"CLIP_FACTS\"}".getBytes(StandardCharsets.UTF_8));
        new HighlightReviewCheckpoint().archiveAudits(
                record.resolve(".highlight-work").toFile(), record.resolve(".record-meta/review-audit.zip").toFile());
        Files.write(record.resolve("highlight.mp4"), new byte[]{5});
        files.compact(job);
        assertFalse(Files.exists(record.resolve(".highlight-work")));
        assertFalse(Files.exists(record.resolve("P01.mp4")));
        assertTrue(Files.exists(record.resolve("fileStatus.json")));
        assertTrue(Files.exists(record.resolve("highlight.mp4")));
        try (ZipFile audit = new ZipFile(record.resolve(".record-meta/review-audit.zip").toFile())) {
            assertNotNull(audit.getEntry("headline/final.json"));
            assertNull(audit.getEntry("inputs/candidate.mp4"));
            try (InputStream input = audit.getInputStream(audit.getEntry("headline/final.json"))) {
                assertTrue(IOUtils.toString(input, StandardCharsets.UTF_8).contains("CLIP_FACTS"));
            }
        }
    }
}
