package com.sh.task.worker;

import com.sh.task.model.RecordingTaskState;
import com.sh.common.delivery.RecordingJob;
import org.apache.commons.io.IOUtils;
import org.junit.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.zip.ZipFile;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import com.sh.task.highlight.HighlightReviewCheckpoint;
import static org.junit.Assert.*;

public class RecordingTaskStorageTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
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
                    context.getBean(RecordingTaskStorage.class).directory(RecordingTaskState.pending(job)));
        }
    }

    @Test public void compactionRequiresDeliverableAndPreservesInputDescriptorAndPublicationProgress() throws Exception {
        Path root = temp.newFolder("tasks").toPath(), record = root.resolve("job/record");
        Files.createDirectories(record.resolve(".highlight-work/inputs"));
        Files.write(record.resolve(".highlight-work/inputs/candidate.mp4"), new byte[]{1, 2});
        Files.createDirectories(record.resolve(".record-meta"));
        Files.write(record.resolve(".record-meta/input.json"), new byte[]{3});
        Files.write(record.resolve("fileStatus.json"), new byte[]{4});
        RecordingTaskStorage files = new RecordingTaskStorage();
        Field path = RecordingTaskStorage.class.getDeclaredField("root"); path.setAccessible(true); path.set(files, root);
        files.compact(record); assertTrue(Files.exists(record.resolve(".highlight-work/inputs/candidate.mp4")));
        Files.createDirectories(record.resolve(".highlight-work/headline"));
        Files.write(record.resolve(".highlight-work/headline/final.json"), "{\"origin\":\"DRAFT_REJECTED\"}".getBytes(StandardCharsets.UTF_8));
        new HighlightReviewCheckpoint().archiveAudits(
                record.resolve(".highlight-work").toFile(), record.resolve(".record-meta/review-audit.zip").toFile());
        Files.write(record.resolve("highlight.mp4"), new byte[]{5});
        files.compact(record);
        assertFalse(Files.exists(record.resolve(".highlight-work")));
        assertTrue(Files.exists(record.resolve(".record-meta/input.json")));
        assertTrue(Files.exists(record.resolve("fileStatus.json")));
        assertTrue(Files.exists(record.resolve("highlight.mp4")));
        try (ZipFile audit = new ZipFile(record.resolve(".record-meta/review-audit.zip").toFile())) {
            assertNotNull(audit.getEntry("headline/final.json"));
            assertNull(audit.getEntry("inputs/candidate.mp4"));
            try (InputStream input = audit.getInputStream(audit.getEntry("headline/final.json"))) {
                assertTrue(IOUtils.toString(input, StandardCharsets.UTF_8).contains("DRAFT_REJECTED"));
            }
        }
    }
}
