package com.sh.engine.processor.plugin.highlight;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sh.engine.model.ffmpeg.AbstractCmd;
import org.slf4j.LoggerFactory;
import com.sh.engine.service.impl.VideoMergeServiceImpl;
import java.lang.reflect.Field;
import java.nio.file.Files;
import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.model.highlight.core.HighlightEvidence.InputMapping;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.util.*;
import static org.junit.Assert.*;

public class CandidateMediaCutterTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Test public void includesBothSidesOfACrossFileWindowWithSourceMappings() throws Exception {
        File first = temp.newFile("P01.mp4"), second = temp.newFile("P02.mp4");
        for (File video : Arrays.asList(first, second)) {
            MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i",
                    "color=c=blue:s=160x90:r=10", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                    "-t", "3", "-c:v", "libx264", "-c:a", "aac", video.toString());
        }
        CandidateMediaCutter cutter = new CandidateMediaCutter();
        Field service = CandidateMediaCutter.class.getDeclaredField("videoMergeService");
        service.setAccessible(true);
        service.set(cutter, new VideoMergeServiceImpl());
        File work = temp.newFolder("work");
        List<SeiMediaClock.Source> sources = new SeiMediaClock().read(Arrays.asList(first, second));
        Logger logger = (Logger) LoggerFactory.getLogger(AbstractCmd.class);
        ListAppender<ILoggingEvent> commands = new ListAppender<>();
        commands.start();
        logger.addAppender(commands);
        List<InputMapping> result;
        try {
            result = cutter.cut(work.toPath(), sources,
                    Collections.singletonList(new CandidateRecallPlanner.Window(2, 4, 1, "cross-file")), "test-recording");
        } finally {
            logger.detachAppender(commands);
            commands.stop();
        }
        // 两个源分片分别享有一小时，后续探测和校验仍使用短超时。
        List<Long> timeouts = new ArrayList<>();
        for (ILoggingEvent event : commands.list) {
            if (event.getMessage().contains("timeoutSeconds")) { timeouts.add((Long) event.getArgumentArray()[1]); }
        }
        assertEquals(Arrays.asList(3600L, 3600L), timeouts.subList(0, 2));
        assertEquals(Arrays.asList(120L, 120L), timeouts.subList(timeouts.size() - 2, timeouts.size()));
        assertEquals(1, result.size());
        InputMapping candidate = result.get(0);
        assertEquals("test-recording", candidate.getTimelineOrigin().getRecordingId());
        assertEquals(2, candidate.getTimelineOrigin().getOffset(), .01);
        assertEquals(2, candidate.getDuration(), .25);
        assertTrue(new File(candidate.getFile()).length() > 0);
        assertEquals(candidate.getModified(), cutter.cut(work.toPath(), sources,
                Collections.singletonList(new CandidateRecallPlanner.Window(2, 4, 1, "cross-file")), "test-recording")
                .get(0).getModified());
    }

    @Test public void missingPartCannotBecomeASuccessfulPartialMerge() throws IOException {
        File first = temp.newFile("P01.mp4");
        Files.write(first.toPath(), new byte[]{1});
        File output = new File(temp.getRoot(), "output.mp4");
        assertFalse(new VideoMergeServiceImpl().concatWithSameVideo(
                Arrays.asList(first.getAbsolutePath(), new File(temp.getRoot(), "missing.mp4").getAbsolutePath()), output));
        assertFalse(output.exists());
    }
}
