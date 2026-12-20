package com.sh.engine.processor.plugin.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.config.utils.DateUtil;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;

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
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        File work = new File(recording, ".highlight-work");
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(), Collections.singletonList(source), work);
        List<CandidateRecallPlanner.Window> windows = planner.recall(context, sources(source),
                Collections.emptyList(), HighlightGame.LOL, null);
        assertEquals(1, windows.size());
        assertTrue(windows.get(0).getScore() > 1);
        List<HighlightEvidence.ChatLine> mapped = JSON.parseArray(new String(Files.readAllBytes(
                new File(work, "candidate-danmaku.json").toPath()), StandardCharsets.UTF_8), HighlightEvidence.ChatLine.class);
        assertEquals(10, mapped.size());
        assertEquals("reaction0", mapped.get(0).getText());
        assertEquals(20, mapped.get(0).getSecond(), 0);
        assertEquals(HighlightEvidence.ChatTimeBasis.RECORDER_RELATIVE, mapped.get(0).getTimeBasis());
        assertEquals("\"RECORDER_RELATIVE\"", new String(Files.readAllBytes(new File(work, "chat-alignment.json").toPath()), StandardCharsets.UTF_8));
        assertFalse(new String(Files.readAllBytes(new File(work, "clock.json").toPath()), StandardCharsets.UTF_8).contains("wallMillis"));
    }

    @Test public void wrongSessionFallsBackToGameOnlyForLeague() throws Exception {
        File recording = temp.newFolder(DateUtil.formatTime(new Date(WALL), DateUtil.YYYY_MM_DD_HH_MM_SS_V2));
        File source = new File(recording, "P01.mp4"); Files.write(source.toPath(), new byte[]{1});
        Files.write(new File(recording, "damaku.txt").toPath(),
                ("60__SEP__" + (WALL / 1000 + 86460) + "__SEP__reaction__SEP__ffffff\n").getBytes(StandardCharsets.UTF_8));
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(),
                Collections.singletonList(source), new File(recording, ".highlight-work"));
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        assertGameOnly(context, source);
        try {
            planner.recall(context, sources(source), Collections.emptyList(), HighlightGame.VALORANT, null);
            fail("unbound recorder chat was accepted");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("recorder-relative")); }
    }

    @Test public void impossibleSessionDateCannotSupplyHeatEvenWhenItsNormalizedDateMatchesChat() throws Exception {
        File recording = temp.newFolder("2026-02-31-10-00-00");
        File source = new File(recording, "P01.mp4");
        long normalized = DateUtil.covertStr2Date("2026-03-03-10-00-00", DateUtil.YYYY_MM_DD_HH_MM_SS_V2).getTime();
        Files.write(recording.toPath().resolve("damaku.txt"),
                Collections.singletonList("60__SEP__" + (normalized / 1000 + 60) + "__SEP__text__SEP__fff"));
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(),
                Collections.singletonList(source), temp.newFolder());
        assertGameOnly(context, source);
    }

    @Test public void invalidTimestampOnlyDisablesLeagueChatAndPreservesTheParseFailure() throws Exception {
        File recording = temp.newFolder(DateUtil.formatTime(new Date(WALL), DateUtil.YYYY_MM_DD_HH_MM_SS_V2));
        File source = new File(recording, "P01.mp4");
        Files.write(recording.toPath().resolve("damaku.txt"), Arrays.asList(
                "60__SEP__1796010060__SEP__ok__SEP__fff", "bad__SEP__1796010060__SEP__invalid__SEP__fff"));
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(),
                Collections.singletonList(source), temp.newFolder());
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        assertGameOnly(context, source);
        try {
            planner.recall(context, sources(source), Collections.emptyList(), HighlightGame.VALORANT, null);
            fail("Invalid timestamp was accepted");
        } catch (IOException error) {
            assertTrue(ExceptionUtils.getRootCause(error) instanceof NumberFormatException);
        }
    }

    @Test public void invalidChatFileDoesNotSilentlyDisableLeagueChat() throws Exception {
        // 即使目录名也无法对时，文件错误仍必须阻止交付。
        File recording = temp.newFolder("unknown-session");
        File source = new File(recording, "P01.mp4");
        Files.createDirectory(recording.toPath().resolve("damaku.txt"));
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(),
                Collections.singletonList(source), temp.newFolder());
        try {
            new CandidateRecallPlanner().recall(context, sources(source), Collections.emptyList(), HighlightGame.LOL, null);
            fail("Invalid chat path accepted as missing chat");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("danmaku"));
        }
    }

    @Test public void invalidSessionDoesNotHideUnreadableChatContent() throws Exception {
        File recording = temp.newFolder("unknown-session");
        Files.write(recording.toPath().resolve("damaku.txt"), new byte[]{(byte) 0xff});
        assertInvalidChat(recording, MalformedInputException.class);
    }

    @Test public void clockMismatchDoesNotHideBrokenRowsLaterInTheFile() throws Exception {
        File recording = temp.newFolder(DateUtil.formatTime(new Date(WALL), DateUtil.YYYY_MM_DD_HH_MM_SS_V2));
        Files.write(recording.toPath().resolve("damaku.txt"), Arrays.asList(
                "60__SEP__" + (WALL / 1000 + 86460) + "__SEP__wrong-session__SEP__fff", "broken"));
        assertInvalidChat(recording, IOException.class);
    }

    private void assertInvalidChat(File recording, Class<? extends IOException> type) throws IOException {
        File source = new File(recording, "P01.mp4");
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(),
                Collections.singletonList(source), temp.newFolder());
        try {
            new CandidateRecallPlanner().recall(context, sources(source), Collections.emptyList(), HighlightGame.LOL, null);
            fail("Damaged chat was accepted as an alignment failure");
        } catch (IOException expected) {
            assertEquals(type, expected.getClass());
        }
        assertFalse(new File(context.getWorkDirectory(), "recall.json").exists());
    }

    private void assertGameOnly(HighlightProcessContext context, File source) throws IOException {
        new CandidateRecallPlanner().recall(context, sources(source), Collections.emptyList(), HighlightGame.LOL, null);
        Path work = context.getWorkDirectory().toPath();
        assertEquals("\"NONE\"", new String(Files.readAllBytes(work.resolve("chat-alignment.json")), StandardCharsets.UTF_8));
        assertEquals("[]", new String(Files.readAllBytes(work.resolve("candidate-danmaku.json")), StandardCharsets.UTF_8));
    }

    private List<SeiMediaClock.Source> sources(File source) {
        return Collections.singletonList(new SeiMediaClock.Source(source, 400, 0, Collections.emptyList()));
    }

    @Test public void unmappedSeiTailDoesNotBlockValidChatOrAppearInEvidence() throws Exception {
        File recording = temp.newFolder();
        File source = new File(recording, "P01.mp4");
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 10; i++) { lines.add("60__SEP__1796010060__SEP__ok" + i + "__SEP__fff"); }
        lines.add("430__SEP__1796010430__SEP__after__SEP__fff");
        Files.write(recording.toPath().resolve("damaku.txt"), lines);
        List<SeiMediaClock.Source> sources = Collections.singletonList(new SeiMediaClock.Source(source, 400, 0,
                Arrays.asList(new SeiMediaClock.Anchor(0, WALL), new SeiMediaClock.Anchor(400, WALL + 400000))));
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        File work = new File(recording, "work");
        HighlightProcessContext context = new HighlightProcessContext(recording.toString(), Collections.singletonList(source), work);
        assertEquals(1, planner.recall(context, sources, Collections.emptyList(), HighlightGame.LOL, null).size());
        String saved = new String(Files.readAllBytes(work.toPath().resolve("candidate-danmaku.json")), StandardCharsets.UTF_8);
        assertEquals(10, JSON.parseArray(saved).size());
        assertFalse(saved.contains("after"));
        assertFalse(new File(work, "P01.mp4.danmaku.txt").exists());
    }
}
