package com.sh.engine.processor.plugin.highlight.analysis;

import com.sh.engine.model.highlight.core.HighlightEvidence.ChatLine;
import com.sh.engine.processor.plugin.highlight.analysis.DanmakuCandidateRecall.Peak;
import java.util.ArrayList;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class DanmakuCandidateRecallClockTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final long WALL = 1796010000000L;

    @Test public void clockBreaksDivideBucketsAndDoNotInventSilentHistory() throws Exception {
        File file = temporary.newFile();
        StringBuilder rows = new StringBuilder();
        for (int second : Arrays.asList(60, 115, 200, 360)) { add(rows, second, 10); }
        Files.write(file.toPath(), rows.toString().getBytes(StandardCharsets.UTF_8));
        SeiMediaClock.Source source = clock();
        List<ChatLine> lines = DanmakuCandidateRecall.read(file, Arrays.asList(source), null);
        assertEquals(30, lines.size());
        assertEquals(Arrays.asList(120.0, 240.0), source.boundaries(0, null));
        assertEquals(2, DanmakuCandidateRecall.peaks(lines, 0, 120).size());
        assertTrue(DanmakuCandidateRecall.peaks(lines, 120, 240).isEmpty());
        assertEquals(305, DanmakuCandidateRecall.peaks(lines, 240, 400).get(0).getSecond(), 0);
    }

    @Test public void normalizedSpamCannotProposeAndDistinctTextsAreCappedAtThree() {
        List<ChatLine> rows = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            ChatLine row = new ChatLine();
            row.setText(i % 2 == 0 ? "Ａ b" : "aB");
            rows.add(row);
        }
        assertTrue(DanmakuCandidateRecall.peaks(rows, 0, 60).isEmpty());
        for (int i = 0; i < 6; i++) {
            ChatLine row = new ChatLine();
            row.setText("distinct" + i);
            rows.add(row);
        }
        assertEquals(24, DanmakuCandidateRecall.peaks(rows, 0, 60).get(0).getScore());
    }

    @Test public void skipsLatestTwoBucketsAndUsesMedianIncludingZeroBuckets() {
        List<ChatLine> rows = new ArrayList<>();
        int[] counts = {0, 4, 90, 80, 11};
        for (int i = 0; i < counts.length; i++) {
            for (int j = 0; j < counts[i]; j++) {
                ChatLine row = new ChatLine();
                row.setText("text" + j);
                row.setSecond(i * 10);
                rows.add(row);
            }
        }
        List<Peak> peaks = DanmakuCandidateRecall.peaks(rows, 0, 50);
        assertEquals(24, peaks.get(peaks.size() - 1).getScore());
    }

    @Test
    public void unmappableInputIsAnErrorRatherThanAnEmptyHighlightResult() throws Exception {
        File chat = temporary.newFile("damaku.txt");
        StringBuilder rows = new StringBuilder();
        add(rows, 200, 10);
        Files.write(chat.toPath(), rows.toString().getBytes(StandardCharsets.UTF_8));
        try {
            DanmakuCandidateRecall.read(chat, Arrays.asList(clock()), null);
            fail("Unmappable clock became a normal empty recall");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("reliable media clock"));
        }
    }

    @Test public void recorderMessagesMayArriveOutOfOrderWhileEachTimestampRemainsBound() throws Exception {
        File chat = temporary.newFile("unordered.txt");
        StringBuilder rows = new StringBuilder();
        for (int second : Arrays.asList(62, 60, 61, 64, 60, 63, 61, 60, 64, 62)) {
            rows.append(second).append("__SEP__").append(WALL / 1000 + second)
                    .append("__SEP__reaction").append(second).append("__SEP__ffffff\n");
        }
        Files.write(chat.toPath(), rows.toString().getBytes(StandardCharsets.UTF_8));
        List<Peak> windows = DanmakuCandidateRecall.peaks(
                DanmakuCandidateRecall.read(chat, Arrays.asList(clock()), WALL), 0, 400);
        assertEquals(1, windows.size());
        assertEquals(65, windows.get(0).getSecond(), 0);
    }

    private SeiMediaClock.Source clock() {
        return new SeiMediaClock.Source(new File("source.mp4"), 400, 0, Arrays.asList(
                new SeiMediaClock.Anchor(0, WALL), new SeiMediaClock.Anchor(120, WALL + 120000),
                new SeiMediaClock.Anchor(240, WALL + 300000), new SeiMediaClock.Anchor(360, WALL + 420000)));
    }

    private void add(StringBuilder rows, int second, int count) {
        for (int index = 0; index < count; index++) {
            rows.append("1__SEP__").append(WALL / 1000 + second).append("__SEP__reaction").append(index).append("__SEP__ffffff\n");
        }
    }
}
