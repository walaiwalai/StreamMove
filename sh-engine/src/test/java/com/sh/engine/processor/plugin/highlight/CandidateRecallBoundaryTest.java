package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.processor.plugin.highlight.CandidateRecallPlanner.Window;
import com.sh.engine.processor.plugin.highlight.analysis.DanmakuCandidateRecall.Peak;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class CandidateRecallBoundaryTest {
    @Test public void weakPromptNeedsFourSecondsAndVerifiedKillsUseOnlyTheHigherBase() {
        Event a = RemoteHighlightRules.event("feed", "unknown", "one", 20, 19);
        Event b = RemoteHighlightRules.event("feed", "unknown", "two", 23.99, 22);
        a.setWeak(true);
        b.setWeak(true);
        assertEquals(14, CandidateRecallPlanner.gameScore(Arrays.asList(a, b)));
        b.setFirstSeen(24);
        assertEquals(24, CandidateRecallPlanner.gameScore(Arrays.asList(a, b)));
        b.setTargets(2);
        assertEquals(34, CandidateRecallPlanner.gameScore(Arrays.asList(a, b)));
        a.setPressure(true);
        b.setOutcome(true);
        assertEquals(60, CandidateRecallPlanner.gameScore(Arrays.asList(a, b)));
    }

    @Test public void lateReactionExtendsWithoutRescoringOrBridgingRoundBoundary() {
        Event a = RemoteHighlightRules.event("kill", "self", "one", 60, 59);
        Event b = RemoteHighlightRules.event("kill", "self", "two", 84, 83);
        a.setTargets(1);
        b.setTargets(1);
        List<Window> windows = CandidateRecallPlanner.proposals(Arrays.asList(a,b),
                Arrays.asList(new Peak(105, 12), new Peak(145, 30)), 0, 200);
        Window game = windows.stream().filter(row -> row.getGameScore() == 34).findFirst().get();
        assertEquals(46, game.getScore(), 0);
        assertEquals(20, game.getStart(), 0);
        assertEquals(150, game.getEnd(), 0);
        b.setSegment(1);
        assertTrue(CandidateRecallPlanner.proposals(Arrays.asList(a,b), Collections.emptyList(), 0, 200).isEmpty());
    }

    @Test public void rejectsOverlongUnionAndKeepsOriginalSelection() {
        List<Window> result = CandidateRecallPlanner.mergeAndLimit(Arrays.asList(
                new Window(0, 100, 30, "early"), new Window(90, 210, 50, "best"),
                new Window(180, 270, 25, "extra"), new Window(310, 400, 24, "next")));
        assertEquals(2, result.size());
        assertEquals(90, result.get(0).getStart(), 0);
        assertEquals(270, result.get(0).getEnd(), 0);
        assertEquals(50, result.get(0).getScore(), 0);
    }

    @Test public void repeatedWeakOcrDoesNotDisplaceAnIndependentStrongerReactionUnderBudget() throws Exception {
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        List<CandidateRecallPlanner.Window> candidates = new ArrayList<>();
        for (int index = 0; index < 10; index++) { candidates.add(new CandidateRecallPlanner.Window(0, 80, 1, "repeated notice")); }
        candidates.add(new CandidateRecallPlanner.Window(200, 280, 4, "independent reaction"));
        for (int i = 0; i < 12; i++) {
            double start = 400 + i * 160;
            candidates.add(new CandidateRecallPlanner.Window(start, start + 140, 5, "priority"));
        }
        List<Window> windows = CandidateRecallPlanner.mergeAndLimit(candidates);
        assertEquals(13, windows.size());
        assertEquals(200, windows.get(0).getStart(), 0);
        assertEquals(4, windows.get(0).getScore(), 0);
    }
}
