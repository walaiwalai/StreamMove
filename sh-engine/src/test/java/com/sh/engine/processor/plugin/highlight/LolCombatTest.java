package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.GameFrameDetection.HealthBar;
import com.sh.engine.model.highlight.core.GameFrameDetection.HealthBars;
import com.sh.engine.model.highlight.core.GameFrameDetection.LolFrameDetection;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.Combat;
import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.processor.plugin.highlight.lol.LolRemoteHighlightRules;
import com.sh.engine.model.highlight.core.HighlightClipReview;
import com.sh.engine.model.highlight.core.HighlightClipReview.*;
import com.sh.engine.model.highlight.core.HighlightEditPlan;
import org.junit.Test;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class LolCombatTest {
    private final LolRemoteHighlightRules rules = new LolRemoteHighlightRules();

    @Test public void onePressurePeakAndOneBonusPerFightWithRealOutcome() {
        List<Frame> frames = fight(15, 2, .8);
        HighlightEvidence evidence = rules.interpret(frames);
        Combat combat = gain(evidence).getCombat();
        assertTrue(combat.isOutnumbered());
        assertTrue(combat.isExtreme());
        assertTrue(combat.isReversal());
        assertEquals(26, combat.getAdjustment());
        assertEquals(10, combat.getSurvivalAt(), 0);
        assertEquals(58, CandidateRecallPlanner.gameScore(evidence.getEvents()));
        evidence.attachMedia(11, "video", Collections.emptyList(), Collections.emptyList());
        assertTrue(evidence.combatMoments().contains(10d));
        assertFalse(gain(rules.observe(frames, true)).getCombat().isOutnumbered());
    }

    @Test public void shieldPositionCountsButDoesNotSupplyMissingBloodOrInventReversal() {
        List<Frame> frames = fight(40, 1, null);
        Combat combat = gain(rules.interpret(frames)).getCombat();
        assertEquals(1, combat.getEnemies());
        assertNull(combat.getEnemyHealth());
        assertFalse(combat.isReversal());
        assertEquals(14, CandidateRecallPlanner.gameScore(rules.interpret(frames).getEvents()));
        for (Frame frame : frames) { detection(frame).getHealthBars().setSelf(null); }
        assertNull(gain(rules.interpret(frames)).getCombat());
        for (Frame frame : frames) { detection(frame).setHealthBars(null); }
        assertEquals(14, CandidateRecallPlanner.gameScore(rules.interpret(frames).getEvents()));
    }

    @Test public void dyingAfterTheKillOrMissingHudCannotConfirmSurvival() {
        List<Frame> frames = fight(35, 1, .8);
        assertEquals(44, CandidateRecallPlanner.gameScore(rules.interpret(frames).getEvents()));
        detection(frames.get(7)).setDead(true);
        assertNull(gain(rules.interpret(frames)).getCombat().getSurvivalAt());
        frames.remove(7);
        assertEquals(0, gain(rules.interpret(frames)).getCombat().getAdjustment());
        frames = fight(10, 1, .85);
        for (int i = 5; i < frames.size(); i++) { detection(frames.get(i)).setDeaths(1); }
        Combat trade = gain(rules.interpret(frames)).getCombat();
        assertTrue(trade.getAdjustment() < 0);
        assertNull(trade.getSurvivalAt());
    }

    @Test public void onlyBeforeKillContactCanExplainPressureEvenAcrossMissingKda() {
        List<Frame> frames = fight(30, 1, .9);
        for (int i = 0; i < 5; i++) { detection(frames.get(i)).getHealthBars().setEnemies(Collections.emptyList()); }
        assertEquals(14, CandidateRecallPlanner.gameScore(rules.observe(frames, true).getEvents()));
        frames.set(4, frame(4, 30, 1, .9));
        LolFrameDetection missing = detection(frames.get(4));
        missing.setKills(null);
        missing.setDeaths(null);
        missing.setAssists(null);
        assertEquals(14, CandidateRecallPlanner.gameScore(rules.interpret(frames).getEvents()));
    }

    @Test public void contradictoryHudCannotConfirmSurvivalEvenWithoutAConfirmedNewGame() {
        List<Frame> frames = fight(35, 1, .8);
        for (int i = 7; i < frames.size(); i++) { detection(frames.get(i)).setKills(0); }
        Combat combat = gain(rules.interpret(frames)).getCombat();
        assertNull(combat.getSurvivalAt());
        assertEquals(0, combat.getAdjustment());
    }

    @Test public void aBriefAdvantageOrDeathAfterFightingTwoCannotEarnABonus() {
        List<Frame> frames = fight(40, 2, .8);
        detection(frames.get(6)).setDead(true);
        Combat trade = gain(rules.interpret(frames)).getCombat();
        assertNull(trade.getSurvivalAt());
        assertTrue(trade.getAdjustment() <= 0);
        frames = fight(40, 2, .45);
        for (int i = 0; i < 3; i++) { detection(frames.get(i)).getHealthBars().setEnemies(Collections.emptyList()); }
        assertFalse(gain(rules.interpret(frames)).getCombat().isOutnumbered());
    }

    @Test public void ongoingDamageProtectsTheDelayedLowAndOutcomeWithoutReusingOldEnemyHealth() throws Exception {
        int[] hp = {92, 90, 88, 84, 70, 71, 55, 47, 25, 16, 11, 9, 8, 7, 8, 10, 11};
        List<Frame> frames = new ArrayList<>();
        for (int i = 0; i < hp.length; i++) {
            Frame frame = frame(i, hp[i], 1, .9);
            detection(frame).setKills(i < 11 ? 0 : 1);
            if (i > 4) { detection(frame).getHealthBars().setEnemies(Collections.emptyList()); }
            frames.add(frame);
        }
        HighlightClipReview review = review(frames, 11);
        Combat fight = gain(review.getEvidence()).getCombat();
        assertNotNull(fight);
        assertEquals(0, fight.getAdjustment());
        assertEquals(0, fight.getPressurePoints());
        assertFalse(fight.isReversal());
        assertEquals(13, fight.getLowAt(), 0);
        assertEquals(16, fight.getSurvivalAt(), 0);
        assertTrue(review.getEvidence().combatMoments().containsAll(Arrays.asList(13d, 16d)));
        assertTrue(HighlightEditPlan.requiredIntervals(review).stream().anyMatch(range ->
                range.getSecondFromVideoStart() <= 1 && range.getSecondToVideoEnd() > 16));
        detection(frames.get(8)).setDead(true);
        assertNull(gain(rules.interpret(frames)).getCombat());
        for (Frame frame : frames) {
            detection(frame).setDead(false);
            detection(frame).setHealth(9);
        }
        assertNull(gain(rules.interpret(frames)).getCombat());
    }

    @Test public void temporaryLullBeforeReengagementAndDeathIsNotAnEscape() {
        List<Frame> frames = fight(8, 1, .7);
        for (int i = 0; i < frames.size(); i++) {
            LolFrameDetection row = detection(frames.get(i));
            row.setKills(i < 10 ? 0 : 1);
            if (i >= 3 && i <= 6) { row.getHealthBars().setEnemies(Collections.emptyList()); }
            if (i >= 8) { row.setDead(true); row.setDeaths(1); }
        }
        detection(frames.get(0)).setHealth(55);
        assertFalse(rules.interpret(frames).getEvents().stream().anyMatch(event -> "low_health_escape".equals(event.getKind())));
    }

    @Test public void nearbyAlliesAndDistantEnemiesDoNotQualifyAsOneAgainstMany() {
        List<Frame> frames = fight(90, 2, .1);
        for (Frame frame : frames) { detection(frame).getHealthBars().setAllies(Collections.singletonList(bar(850, 1d))); }
        assertFalse(gain(rules.interpret(frames)).getCombat().isOutnumbered());
        for (Frame frame : frames) { detection(frame).getHealthBars().getEnemies().get(1).setX(1800); }
        Combat easy = gain(rules.interpret(frames)).getCombat();
        assertEquals(1, easy.getEnemies());
        assertEquals(-8, easy.getAdjustment());
    }

    @Test public void escapeNeedsDamageContactAndVisibleDisengagement() {
        List<Frame> frames = fight(8, 1, .8);
        for (Frame frame : frames) { detection(frame).setKills(0); }
        detection(frames.get(0)).setHealth(55);
        for (int i = 4; i < frames.size(); i++) { detection(frames.get(i)).getHealthBars().setEnemies(Collections.emptyList()); }
        HighlightEvidence evidence = rules.interpret(frames);
        assertTrue(evidence.getEvents().stream().anyMatch(event -> "low_health_escape".equals(event.getKind())));
        assertEquals(0, evidence.getObservedSelfKills());
        assertEquals(24, CandidateRecallPlanner.gameScore(evidence.getEvents()));
        // 末帧死亡数增加，虽不足以产生稳定 KDA 事件，也不能再据此宣称脱险。
        detection(frames.get(10)).setDeaths(1);
        assertFalse(rules.interpret(frames).getEvents().stream().anyMatch(Event::isEligibleSelf));
        detection(frames.get(10)).setDeaths(0);
        for (int i = 4; i < frames.size(); i++) { detection(frames.get(i)).setHealthBars(null); }
        assertFalse(rules.interpret(frames).getEvents().stream().anyMatch(Event::isEligibleSelf));
    }

    @Test public void reviewIncludesLeadAndDoesNotTakePressureFromAnEarlierGame() {
        List<Frame> frames = fight(42, 1, .9);
        for (int i = 0; i < 12; i++) { frames.add(frame(i + 11, 42, 1, .9)); }
        for (Frame frame : frames) { detection(frame).setKills(frame.getPts() < 17 ? 0 : 1); }
        HighlightEvidence evidence = rules.interpret(frames);
        evidence.attachMedia(23, "video", Collections.emptyList(), Collections.emptyList());
        assertEquals(0, evidence.reviewWindows().get(0).getContextStart(), 0);
        for (Frame frame : frames) {
            detection(frame).setGameTime(frame.getPts() < 14 ? 300 : 10);
            if (frame.getPts() >= 14) { detection(frame).setHealthBars(null); }
        }
        assertNull(gain(rules.interpret(frames)).getCombat());
    }

    @Test public void clipKeepsTheWholeFightAndRaisesOnlyTheVerifiedTurnaroundCap() throws Exception {
        HighlightClipReview review = review(fight(35, 1, .85), 5);
        assertTrue(review.isAccepted());
        assertEquals(9d, review.getDecision().getScore(), 0);
        assertEquals(0d, review.getStart(), 0);
        assertEquals(11d, review.getEnd(), 0);
        assertTrue(HighlightEditPlan.requiredIntervals(review).stream().anyMatch(range ->
                range.getSecondFromVideoStart() == 0 && range.getSecondToVideoEnd() >= 10));
        assertEquals(6d, review(fight(35, 1, .40), 5).getDecision().getScore(), 0);
    }

    @Test public void nonzeroFirstFrameStillCoversTheFirstKillAndTheFinalDeath() throws Exception {
        List<Frame> frames = fight(18, 2, .7);
        for (int i = 0; i < frames.size(); i++) {
            LolFrameDetection row = detection(frames.get(i));
            if (i < 2) { row.setHealth(95); }
            row.setKills(i < 4 ? 0 : i < 6 ? 1 : i < 8 ? 2 : 3);
            if (i >= 9) { row.setDeaths(1); }
            frames.set(i, new Frame(i + .05, "fixture", row));
        }
        HighlightClipReview review = review(frames, 6);
        assertTrue(review.getValidationIssue(), review.isAccepted());
        assertEquals(.05, review.getStart(), 0);
        assertEquals(11, review.getEnd(), 0);
        assertEquals(3, review.outputEvidence().getObservedSelfKills());
        assertEquals(1, review.outputEvidence().getObservedSelfDeaths());
    }

    private HighlightClipReview review(List<Frame> frames, int kill) throws Exception {
        HighlightEvidence evidence = rules.interpret(frames);
        evidence.attachMedia(frames.size(), "video", Collections.emptyList(), Collections.emptyList());
        Map<String, ImageEvidence> images = new LinkedHashMap<>();
        for (Frame frame : frames) {
            images.put("f" + (int) frame.getPts(), new ImageEvidence(frame.getPts(), frame.getImage(), "test"));
        }
        Decision decision = new Decision();
        decision.setOutcome("highlight");
        decision.setKind(Kind.MECHANICAL_OUTPLAY);
        decision.setActor("self");
        decision.setScore(9d);
        decision.setReason("反打");
        decision.setStartEvidenceId("f" + (kill - 1));
        decision.setCoreEvidenceId("f" + kill);
        decision.setEndEvidenceId("f" + (kill + 1));
        decision.setEvidenceIds(Arrays.asList(decision.getStartEvidenceId(), decision.getCoreEvidenceId(), decision.getEndEvidenceId()));
        Action action = new Action();
        action.setType(ActionType.TURN_AND_KILL);
        action.setDescription("转身反打并击杀");
        action.setEvidenceIds(decision.getEvidenceIds());
        decision.setAction(action);
        List<LifeCheck> checks = new ArrayList<>();
        for (String id : decision.getEvidenceIds()) {
            LifeCheck check = new LifeCheck();
            check.setEvidenceId(id);
            check.setState("alive");
            checks.add(check);
        }
        decision.setLifeStates(checks);
        return new HighlightClipReview(new File("video"), decision, evidence, images, "action-001");
    }

    private static Event gain(HighlightEvidence evidence) {
        return evidence.getEvents().stream().filter(event -> event.getTargets() > 0).findFirst().get();
    }

    private static List<Frame> fight(int health, int enemies, Double enemyHealth) {
        List<Frame> frames = new ArrayList<>();
        for (int i = 0; i <= 10; i++) { frames.add(frame(i, health, enemies, enemyHealth)); }
        return frames;
    }

    private static Frame frame(int time, int health, int enemies, Double ratio) {
        LolFrameDetection row = new LolFrameDetection();
        row.setKills(time < 5 ? 0 : 1);
        row.setDeaths(0);
        row.setAssists(0);
        row.setHealth(health);
        row.setMaxHealth(100);
        row.setWidth(1920);
        row.setHeight(1080);
        HealthBars bars = new HealthBars();
        bars.setSelf(bar(900, .95));
        bars.setAllies(Collections.emptyList());
        bars.setEnemies(enemies == 1 ? Collections.singletonList(bar(1000, ratio))
                : Arrays.asList(bar(1000, ratio), bar(700, ratio)));
        row.setHealthBars(bars);
        return new Frame(time, "fixture", row);
    }

    private static LolFrameDetection detection(Frame frame) { return (LolFrameDetection) frame.getDetection(); }

    private static HealthBar bar(int x, Double ratio) {
        HealthBar bar = new HealthBar();
        bar.setX(x);
        bar.setY(500);
        bar.setHealthRatio(ratio);
        return bar;
    }
}
