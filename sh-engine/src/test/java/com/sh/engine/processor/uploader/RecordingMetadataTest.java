package com.sh.engine.processor.uploader;

import com.sh.config.model.config.StreamerConfig;
import com.sh.common.uploader.PublicationMetadata;
import java.util.Arrays;
import com.sh.common.model.storage.RecordingProgress;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.*;

public class RecordingMetadataTest {
    @Rule
    public TemporaryFolder videos = new TemporaryFolder();

    @Test public void webPlatformsShareTextAndTagsButOnlyDouyinUsesLocation() throws Exception {
        String path = videos.newFolder("2026-12-07-19-30-00").getAbsolutePath();
        new RecordingProgress().writeSelfToFile(path);
        StreamerConfig config = StreamerConfig.builder().name("主播").templateTitle("${name}")
                .desc("决赛").tags(Collections.singletonList("比赛")).location("杭州").build();
        for (String platform : Arrays.asList("DOU_YIN_WEB", "WECHAT_VIDEO_WEB", "MEI_TUAN_VIDEO")) {
            PublicationMetadata metadata = RecordingMetadata.forPlatform(platform, config, path);
            assertEquals("主播", metadata.getTitle());
            assertEquals("决赛", metadata.getDesc());
            assertEquals(config.getTags(), metadata.getTags());
            assertEquals("DOU_YIN_WEB".equals(platform) ? "杭州" : null, metadata.getLocation());
        }
    }

    @Test public void originalRecordingKeepsTemplateAndBiliFields() throws Exception {
        File directory = videos.newFolder("2026-12-07-19-30-00");
        String path = directory.getAbsolutePath();
        RecordingProgress status = new RecordingProgress();
        status.setStreamTitle("决赛");
        status.writeSelfToFile(path);
        StreamerConfig config = StreamerConfig.builder().name("主播").tid(17).cover("cover")
                .tags(Collections.singletonList("比赛")).templateTitle("${name} ${streamTitle} ${date}").build();
        BiliPublicationMetadata bili = RecordingMetadata.forBili(config, path);
        assertEquals("主播 决赛 2026-12-07", bili.getTitle());
        assertEquals(bili.getTitle(), bili.getDynamic());
        assertEquals(config.getTags(), bili.getTags());
        assertEquals(config.getCover(), bili.getCover());
        assertEquals(config.getTid(), bili.getTid());
        assertEquals(Integer.valueOf(1), bili.getCopyright());
        assertNull(RecordingMetadata.forPlatform("ALI_PAN", config, path));
        Files.createFile(directory.toPath().resolve("带弹幕-P01.mp4"));
        assertEquals("主播-带弹幕 决赛 2026-12-07", RecordingMetadata.forPlatform("DOU_YIN_WEB", config, path).getTitle());
    }
}
