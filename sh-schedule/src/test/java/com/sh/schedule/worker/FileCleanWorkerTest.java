package com.sh.schedule.worker;

import cn.hutool.extra.spring.SpringUtil;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.StatusManager;
import com.sh.config.model.config.CommonParamKey;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.message.service.MsgSendService;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FileCleanWorkerTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void completedDirectoryNeedsNoRedisOrReadableMetadata() throws Exception {
        File directory = temporaryFolder.newFolder("test", "done");
        FileStatusModel status = new FileStatusModel();
        status.finishPost("BILI_WEB");
        status.finishPost("DOU_YIN_WEB");
        status.writeSelfToFile(directory.toString());
        Files.write(directory.toPath().resolve(".record-meta"), new byte[]{1});
        clean(directory, 0);
        assertFalse(directory.exists());
    }

    @Test
    public void cleaningNeverStartsTheFailureClockOrExpiresAnUnattemptedPlatform() throws Exception {
        File directory = temporaryFolder.newFolder("test", "waiting");
        File raw = new File(directory, "P01.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        FileStatusModel status = new FileStatusModel();
        status.writeSelfToFile(directory.toString());
        clean(directory, 24);
        assertTrue(FileStatusModel.loadFromFile(directory.toString()).getFirstPostFailureTimeMap().isEmpty());

        status.failPost("DOU_YIN_WEB", 1L);
        status.writeSelfToFile(directory.toString());
        clean(directory, 48);
        assertTrue(raw.isFile());
        status.failPost("BILI_WEB", 0L);
        status.writeSelfToFile(directory.toString());
        clean(directory, 48);
        assertTrue(raw.isFile());
    }

    @Test
    public void rawRecordingSurvivesUntilOnlyShortVideoPublicationIsPending() throws Exception {
        File directory = temporaryFolder.newFolder("test", "retry");
        FileStatusModel status = new FileStatusModel();
        status.failPost("BILI_WEB", 1L);
        status.failPost("DOU_YIN_WEB", 1L);
        status.writeSelfToFile(directory.toString());
        File raw = new File(directory, "P01.mp4");
        File highlight = new File(directory, "highlight.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        Files.write(highlight.toPath(), new byte[]{2});
        clean(directory, 6);
        assertTrue(raw.isFile());
        status.finishPost("BILI_WEB");
        status.writeSelfToFile(directory.toString());
        clean(directory, 5);
        assertTrue(raw.isFile());
        clean(directory, 6);
        assertFalse(raw.exists());
        assertTrue(highlight.isFile());
        clean(directory, 24);
        assertFalse(directory.exists());
    }

    @Test
    public void missingOrEmptyHighlightCannotTriggerIntermediateDeletion() throws Exception {
        File directory = temporaryFolder.newFolder("test", "incomplete");
        File raw = new File(directory, "P01.mp4");
        Files.write(raw.toPath(), new byte[]{1});
        FileCleanWorker.keepHighlightAndStatusOnly(directory);
        assertTrue(raw.isFile());
        Files.createFile(directory.toPath().resolve("highlight.mp4"));
        FileCleanWorker.keepHighlightAndStatusOnly(directory);
        assertTrue(raw.isFile());
    }

    private void clean(File directory, int hours) throws Exception {
        Field configs = ConfigFetcher.class.getDeclaredField("name2StreamerMap");
        configs.setAccessible(true);
        Object previous = configs.get(null);
        ApplicationContext previousContext = SpringUtil.getApplicationContext();
        try (StaticApplicationContext context = new StaticApplicationContext()) {
            if (hours > 0) {
                context.getBeanFactory().registerSingleton("parameters", new CommonParamCache() {
                    @Override public int getInt(CommonParamKey key, int defaultValue) { return defaultValue; }
                });
            }
            context.refresh();
            new SpringUtil().setApplicationContext(context);
            StreamerConfig config = StreamerConfig.builder().name("test")
                    .uploadPlatforms(Arrays.asList("BILI_WEB", "DOU_YIN_WEB")).build();
            configs.set(null, Collections.singletonMap("test", config));
            Method clean = FileCleanWorker.class.getDeclaredMethod("cleanRecord", File.class,
                    StatusManager.class, MsgSendService.class, long.class);
            clean.setAccessible(true);
            MsgSendService messages = new MsgSendService() {
                @Override public void sendText(String message) { assertTrue(message.contains(directory.toString())); }
                @Override public void sendImage(File imageFile) { throw new AssertionError("unexpected image"); }
            };
            clean.invoke(new FileCleanWorker(), new File(directory, "fileStatus.json"), new StatusManager(),
                    messages, 1L + TimeUnit.HOURS.toMillis(hours));
        } finally {
            new SpringUtil().setApplicationContext(previousContext);
            configs.set(null, previous);
        }
    }

    @Test
    public void keepsOnlyHighlightAndInternalStatusFile() throws Exception {
        File recordDir = temporaryFolder.newFolder("2026-08-02-11-02-00");
        File highlight = new File(recordDir, "highlight.mp4");
        File status = new File(recordDir, "fileStatus.json");
        File rawVideo = new File(recordDir, "P01.mp4");
        File tempFile = new File(recordDir, "temp.txt");
        File coverDir = new File(recordDir, "DOU_YIN_WEB-cover");
        File metadata = new File(recordDir, ".record-meta");
        assertTrue(metadata.mkdir());
        assertTrue(coverDir.mkdir());
        Files.write(highlight.toPath(), new byte[]{1});
        Files.write(status.toPath(), new byte[]{2});
        Files.write(rawVideo.toPath(), new byte[]{3});
        Files.write(tempFile.toPath(), new byte[]{4});
        Files.write(new File(coverDir, "highlight#1.jpg").toPath(), new byte[]{5});

        FileCleanWorker.keepHighlightAndStatusOnly(recordDir);

        assertTrue(highlight.isFile());
        assertTrue(status.isFile());
        assertFalse(rawVideo.exists());
        assertFalse(tempFile.exists());
        assertFalse(coverDir.exists());
        assertTrue(metadata.isDirectory());
        assertEquals(3, recordDir.listFiles().length);
    }

    @Test
    public void preservesFirstFailureTimeUntilPlatformSucceeds() {
        FileStatusModel status = new FileStatusModel();
        status.failPost("DOU_YIN_WEB", 100L);
        status.failPost("DOU_YIN_WEB", 200L);

        assertEquals(100L,
                status.getEarliestPostFailureTime(Arrays.asList("DOU_YIN_WEB")));

        status.finishPost("DOU_YIN_WEB");
        assertEquals(0L,
                status.getEarliestPostFailureTime(Arrays.asList("DOU_YIN_WEB")));
    }

    @Test
    public void persistsFirstFailureTimeInFileStatus() throws Exception {
        File recordDir = temporaryFolder.newFolder("2026-08-03-10-00-00");
        FileStatusModel status = new FileStatusModel();
        status.failPost("WECHAT_VIDEO_WEB", 123456L);
        status.writeSelfToFile(recordDir.getAbsolutePath());

        FileStatusModel restored = FileStatusModel.loadFromFile(recordDir.getAbsolutePath());

        assertEquals(123456L,
                restored.getEarliestPostFailureTime(Arrays.asList("WECHAT_VIDEO_WEB")));
    }
}
