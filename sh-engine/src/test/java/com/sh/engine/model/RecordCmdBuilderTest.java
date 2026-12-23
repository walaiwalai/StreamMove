package com.sh.engine.model;

import com.sh.config.model.config.StreamerConfig;
import com.sh.engine.constant.StreamChannelTypeEnum;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;

import static org.junit.Assert.assertTrue;

public class RecordCmdBuilderTest {
    @Rule
    public TemporaryFolder directory = new TemporaryFolder();

    @Test public void resumeCountsOnlyRecordingSegmentsOfTheCurrentFormat() throws IOException {
        StreamerConfig config = StreamerConfig.builder().recordMode("t_240").recordFormat("mp4").build();
        RecordCmdBuilder builder = new RecordCmdBuilder(config, StreamChannelTypeEnum.BILI.getType(),
                directory.getRoot().getPath());
        directory.newFile("highlight.mp4");
        directory.newFile("P10.ts");
        assertTrue(builder.streamUrl("fixture").build().contains("-segment_start_number 1 "));
        directory.newFile("P08.mp4");
        directory.newFile("P02.mp4");
        assertTrue(builder.vodM3u8("fixture").build().contains("-segment_start_number 9 "));
    }
}
