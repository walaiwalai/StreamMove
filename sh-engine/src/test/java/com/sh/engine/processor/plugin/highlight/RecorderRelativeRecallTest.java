package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.processor.plugin.highlight.lol.LolRemoteHighlightRules;
import com.alibaba.fastjson.JSON;
import com.sh.config.utils.DateUtil;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class RecorderRelativeRecallTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final long WALL = 1796010000000L;

    @Test public void fullRecorderSegmentsUseValidatedRelativeTimeWithoutInventingSeiAnchors() throws Exception {
        File recording = temp.newFolder(DateUtil.formatTime(new Date(WALL), DateUtil.YYYY_MM_DD_HH_MM_SS_V2));
        File source = new File(recording, "P01.mp4"); Files.write(source.toPath(), new byte[]{1});
        File chat = new File(recording, "damaku.txt");
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < 10; i++) { lines.append("60__SEP__").append(WALL / 1000 + 60).append("__SEP__reaction").append(i).append("__SEP__ffffff\n"); }
        Files.write(chat.toPath(), lines.toString().getBytes(StandardCharsets.UTF_8));
        CandidateRecallPlanner planner = planner(source);
        File work = new File(recording, ".highlight-work");
        List<CandidateRecallPlanner.Window> windows = planner.recall(new HighlightProcessContext(recording.toString(),
                Collections.singletonList(source), work), Collections.emptyList(), new LolRemoteHighlightRules());
        assertEquals(1, windows.size());
        assertTrue(windows.get(0).getScore() > 1);
        List<HighlightEvidence.ChatLine> mapped = JSON.parseArray(new String(Files.readAllBytes(
                new File(work, "candidate-danmaku.json").toPath()), StandardCharsets.UTF_8), HighlightEvidence.ChatLine.class);
        assertEquals(10, mapped.size());
        assertEquals("reaction0", mapped.get(0).getText());
        assertEquals(45, mapped.get(0).getSecond(), 0);
        assertEquals(HighlightEvidence.ChatTimeBasis.RECORDER_RELATIVE, mapped.get(0).getTimeBasis());
        assertEquals("\"RECORDER_RELATIVE\"", new String(Files.readAllBytes(new File(work, "chat-alignment.json").toPath()), StandardCharsets.UTF_8));
        assertFalse(new String(Files.readAllBytes(new File(work, "clock.json").toPath()), StandardCharsets.UTF_8).contains("wallMillis"));
    }

    @Test public void wrongSessionCannotBecomeAnEmptyOrMisalignedRecall() throws Exception {
        File recording = temp.newFolder(DateUtil.formatTime(new Date(WALL), DateUtil.YYYY_MM_DD_HH_MM_SS_V2));
        File source = new File(recording, "P01.mp4"); Files.write(source.toPath(), new byte[]{1});
        Files.write(new File(recording, "damaku.txt").toPath(),
                ("60__SEP__" + (WALL / 1000 + 86460) + "__SEP__reaction__SEP__ffffff\n").getBytes(StandardCharsets.UTF_8));
        try {
            planner(source).recall(new HighlightProcessContext(recording.toString(), Collections.singletonList(source),
                    new File(recording, ".highlight-work")), Collections.emptyList(), new LolRemoteHighlightRules());
            fail("unbound recorder chat was accepted");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("recorder-relative")); }
    }

    private CandidateRecallPlanner planner(File source) throws Exception {
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        SeiMediaClock clock = mock(SeiMediaClock.class);
        when(clock.read(anyList())).thenReturn(Collections.singletonList(
                new SeiMediaClock.Source(source, 400, 0, Collections.emptyList())));
        Field dependency = CandidateRecallPlanner.class.getDeclaredField("clock");
        dependency.setAccessible(true); dependency.set(planner, clock);
        return planner;
    }

    @Test public void unmappedSeiTailDoesNotBlockValidChatOrAppearInEvidence() throws Exception {
        File recording = temp.newFolder();
        File source = new File(recording, "P01.mp4");
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 10; i++) { lines.add("60__SEP__1796010060__SEP__ok" + i + "__SEP__fff"); }
        lines.add("430__SEP__1796010430__SEP__after__SEP__fff");
        Files.write(recording.toPath().resolve("damaku.txt"), lines);
        SeiMediaClock clock = mock(SeiMediaClock.class);
        when(clock.read(anyList())).thenReturn(Collections.singletonList(new SeiMediaClock.Source(source, 400, 0,
                Arrays.asList(new SeiMediaClock.Anchor(0, WALL), new SeiMediaClock.Anchor(400, WALL + 400000)))));
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        Field field = CandidateRecallPlanner.class.getDeclaredField("clock");
        field.setAccessible(true);
        field.set(planner, clock);
        File work = new File(recording, "work");
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(), Collections.singletonList(source), work);
        assertEquals(1, planner.recall(context, Collections.emptyList(), new LolRemoteHighlightRules()).size());
        String saved = new String(Files.readAllBytes(work.toPath().resolve("candidate-danmaku.json")), StandardCharsets.UTF_8);
        assertEquals(10, JSON.parseArray(saved).size());
        assertFalse(saved.contains("after"));
        assertFalse(new File(work, "P01.mp4.danmaku.txt").exists());
    }
}
