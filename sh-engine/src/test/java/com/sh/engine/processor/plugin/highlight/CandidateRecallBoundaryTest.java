package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.processor.plugin.highlight.CandidateRecallPlanner.Window;
import com.sh.engine.processor.plugin.highlight.analysis.DanmakuCandidateRecall.Peak;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class CandidateRecallBoundaryTest {
    @Test public void uncoveredSelfDeathUsesOnlyStrongPostDeathReactionsAndNormalWindowRules() {
        Event death = RemoteHighlightRules.event("self_kda_death_gain", "self", "KDA", 60, 55);
        death.setDeltaDeaths(1);
        List<Peak> peaks = Arrays.asList(new Peak(59, 40), new Peak(85, 24), new Peak(100, 32));
        List<Window> candidates = CandidateRecallPlanner.proposals(Collections.singletonList(death), peaks, 0, 120);
        Window window = candidates.stream().filter(row -> row.getGameScore() > 0).findFirst().get();
        assertEquals(42, window.getScore(), 0);
        assertEquals(35, window.getStart(), 0);
        assertEquals(105, window.getEnd(), 0);
        assertEquals(Collections.singleton(60d), window.getEvents());
        assertEquals(Collections.singleton(85d), window.getReactions());
        assertFalse(death.isChange());
        List<Peak> missed = Arrays.asList(new Peak(59, 40), new Peak(70, 23), new Peak(85.1, 40));
        assertTrue(CandidateRecallPlanner.proposals(Collections.singletonList(death), missed, 0, 120)
                .stream().noneMatch(row -> row.getGameScore() > 0));
        death.setActor("unknown");
        assertTrue(CandidateRecallPlanner.proposals(Collections.singletonList(death), peaks, 0, 120)
                .stream().noneMatch(row -> row.getGameScore() > 0));
    }

    @Test public void laterGameWindowAlreadyCoveringDeathKeepsItsOriginalScoreAndAnchors() {
        Event death = RemoteHighlightRules.event("self_kda_death_gain", "self", "KDA", 60, 55);
        death.setDeltaDeaths(1);
        Event battle = RemoteHighlightRules.event("kill", "self", "target", 80, 75);
        battle.setTargets(2);
        List<Window> candidates = CandidateRecallPlanner.proposals(Arrays.asList(death, battle),
                Collections.singletonList(new Peak(70, 35)), 0, 120);
        assertEquals(2, candidates.size());
        Window selected = CandidateRecallPlanner.mergeAndLimit(candidates).get(0);
        assertEquals(34, selected.getScore(), 0);
        assertEquals(Collections.singleton(80d), selected.getEvents());
    }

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
                Arrays.asList(new Peak(105, 12), new Peak(119, 30)), 0, 200);
        Window game = windows.stream().filter(row -> row.getGameScore() == 34).findFirst().get();
        assertEquals(46, game.getScore(), 0);
        assertEquals(35, game.getStart(), 0);
        assertEquals(124, game.getEnd(), 0);
        b.setSegment(1);
        assertTrue(CandidateRecallPlanner.proposals(Arrays.asList(a,b), Collections.emptyList(), 0, 200).isEmpty());
    }

    @Test public void rejectsOverlongUnionAndKeepsOriginalSelection() {
        List<Window> result = CandidateRecallPlanner.mergeAndLimit(Arrays.asList(
                new Window(0, 70, 30, "early"), new Window(60, 125, 50, "best"),
                new Window(105, 170, 25, "extra"), new Window(310, 380, 24, "next")));
        assertEquals(2, result.size());
        assertEquals(60, result.get(0).getStart(), 0);
        assertEquals(170, result.get(0).getEnd(), 0);
        assertEquals(50, result.get(0).getScore(), 0);
    }

    @Test public void overlappingBattleAndDelayedSettlementKeepBothAnchors() {
        Event result = RemoteHighlightRules.event("session_result", "unknown", "result", 96, 92);
        List<Window> candidates = CandidateRecallPlanner.proposals(Collections.singletonList(result),
                Collections.singletonList(new Peak(80, 24)), 0, 150);
        Event battle = RemoteHighlightRules.event("kill", "self", "target", 42, 38);
        battle.setTargets(3);
        Event first = RemoteHighlightRules.event("kill", "self", "other", 21, 17);
        first.setTargets(1);
        candidates.addAll(CandidateRecallPlanner.proposals(Arrays.asList(first, battle),
                Collections.emptyList(), 0, 150));
        List<Window> selected = CandidateRecallPlanner.mergeAndLimit(candidates);
        assertEquals(1, selected.size());
        assertTrue(selected.get(0).getEvents().containsAll(Arrays.asList(42.0, 96.0)));
    }

    @Test public void gameEvidenceWinsOverLouderChatAndOnlyNewSecondsCount() {
        Event event = RemoteHighlightRules.event("kill", "self", "enemy", 60, 59);
        event.setTargets(2);
        List<Window> candidates = CandidateRecallPlanner.proposals(Collections.singletonList(event),
                Arrays.asList(new Peak(200, 40), new Peak(85.1, 35)), 0, 300);
        // 游戏和相邻弹幕重叠 14.9 秒，另有 159.9 秒强峰。只计算净新增时恰好还能选入相邻弹幕。
        candidates.add(new Window(300, 400, 39, "danmaku"));
        candidates.add(new Window(450, 474.9, 38, "danmaku"));
        List<Window> selected = CandidateRecallPlanner.mergeAndLimit(candidates);
        assertEquals(4, selected.size());
        assertEquals(35, selected.get(0).getStart(), 0);
        assertEquals(95.1, selected.get(0).getEnd(), 0.001);
        assertEquals(34, selected.get(0).getGameScore());
    }

    @Test public void limitsBothChatOnlyAndTotalAcrossSegments() {
        List<Window> windows = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            double at = i * 100 + 50;
            windows.add(new Window(at, at + 60, 40, "danmaku"));
        }
        assertEquals(3, CandidateRecallPlanner.mergeAndLimit(windows).size());
        for (int i = 0; i < 16; i++) {
            double at = i * 100 + 2050;
            Event event = RemoteHighlightRules.event("kill", "self", "enemy", at, at - 1);
            event.setTargets(2);
            windows.addAll(CandidateRecallPlanner.proposals(Collections.singletonList(event),
                    Collections.emptyList(), at - 50, at + 50));
        }
        List<Window> selected = CandidateRecallPlanner.mergeAndLimit(windows);
        assertEquals(15, selected.size());
        assertTrue(selected.stream().allMatch(row -> row.getGameScore() == 34));
    }

    @Test public void earlyReactionKeepsDelayedResultWithoutAttributingItToTheStreamer() {
        Event result = RemoteHighlightRules.event("session_result", "unknown", "result", 99, 95);
        assertTrue(CandidateRecallPlanner.proposals(Collections.singletonList(result),
                Collections.emptyList(), 0, 150).isEmpty());
        List<Window> windows = CandidateRecallPlanner.proposals(Collections.singletonList(result),
                Collections.singletonList(new Peak(80, 24)), 0, 150);
        assertEquals(55, windows.get(0).getStart(), 0);
        assertEquals(104, windows.get(0).getEnd(), 0);
        assertFalse(result.isEligibleSelf());
        assertEquals(0, result.getTargets());
    }
}
