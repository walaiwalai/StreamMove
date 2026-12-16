package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.service.impl.VideoMergeServiceImpl;
import java.lang.reflect.Field;
import java.nio.file.Files;
import com.sh.engine.model.highlight.core.HighlightProcessContext;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.task.highlight.HighlightJob.Candidate;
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
        HighlightProcessContext context = new HighlightProcessContext(temp.getRoot().toString(), Arrays.asList(first, second), work);
        List<Candidate> result = cutter.cut(context,
                Collections.singletonList(new CandidateRecallPlanner.Window(2, 4, 1, "cross-file")));
        assertEquals(1, result.size());
        Candidate candidate = result.get(0);
        assertEquals(2, candidate.getSources().size());
        assertEquals("P01.mp4", candidate.getSources().get(0).getSource());
        assertEquals(2, candidate.getSources().get(0).getStart(), .01);
        assertEquals("P02.mp4", candidate.getSources().get(1).getSource());
        assertEquals(1, candidate.getSources().get(1).getCandidateStart(), .01);
        assertEquals(2, candidate.getDuration(), .25);
        assertTrue(new File(work, "c001.mp4").length() > 0);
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
