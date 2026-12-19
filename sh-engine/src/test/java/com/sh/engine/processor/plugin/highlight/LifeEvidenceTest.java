package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.GameFrameDetection.*;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.processor.plugin.highlight.delta.DeltaRemoteHighlightRules;
import com.sh.engine.processor.plugin.highlight.lol.LolRemoteHighlightRules;
import com.sh.engine.processor.plugin.highlight.valorant.ValorantRemoteHighlightRules;
import org.junit.Test;

import java.util.List;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/** 正血量可能残留，分别验证三款游戏中本人活动、死亡和视角切换的取证边界。 */
public class LifeEvidenceTest {
    private final ValorantRemoteHighlightRules valorant = new ValorantRemoteHighlightRules();
    private final DeltaRemoteHighlightRules delta = new DeltaRemoteHighlightRules("甲方玩家");

    @Test public void activeDefuserIsAliveButTeamProgressAndUnattributedHealthAreNotProof() {
        HighlightEvidence evidence = valorant.interpret(Arrays.asList(
                objective(0, null), objective(1, "teammate"), objective(2, "self"), objective(3, "self")));
        assertNull(evidence.minimumHealth(0, 1));
        assertEquals(Double.valueOf(.18), evidence.minimumHealth(2, 3));
        assertEquals("alive", evidence.lifeStateAt(3));
    }

    @Test public void simultaneousDeathWinsOverPersonalActionAndResidualHud() {
        Frame trade = objective(1, "self");
        FeedRow row = new FeedRow();
        row.setKiller("敌方");
        row.setVictim("我");
        row.setConfidence(.99f);
        ((ValorantFrameDetection) trade.getDetection()).setKillFeed(Collections.singletonList(row));
        HighlightEvidence evidence = valorant.interpret(Arrays.asList(trade, objective(2, "self")));
        assertEquals("dead", evidence.lifeStateAt(1));
        assertNull(evidence.minimumHealth(1, 2));
    }

    @Test public void spectatingAndZeroHealthCannotConfirmDefusing() {
        Frame watched = objective(1, "self");
        ((ValorantFrameDetection) watched.getDetection()).setSpectating(true);
        Frame zero = objective(0, "self");
        zero.getDetection().setHealth(0);
        assertNull(valorant.interpret(Collections.singletonList(watched)).minimumHealth(0, 2));
        HighlightEvidence evidence = valorant.interpret(Arrays.asList(zero, objective(1, null)));
        assertEquals("dead", evidence.lifeStateAt(0));
        assertNull(evidence.minimumHealth(0, 2));
    }

    /** 单帧 OCR 零血不能像确认的阵亡战报一样屏蔽剩余回合。 */
    @Test public void isolatedZeroDoesNotDropTheFollowingHandoff() {
        Frame uncertain = objective(4, "self");
        uncertain.getDetection().setHealth(0);
        HighlightEvidence evidence = valorant.observe(Arrays.asList(
                objective(0, "self"), uncertain, objective(8, "teammate"), objective(12, "self")), true);
        assertEquals("dead", evidence.lifeStateAt(4));
        assertEquals("unknown", evidence.lifeStateAt(8));
        assertEquals("alive", evidence.lifeStateAt(12));
        assertTrue(evidence.getBlockedIntervals().isEmpty());
        assertTrue(evidence.getEvents().stream().anyMatch(event -> "teammate".equals(event.getActor())));
    }

    @Test public void onlyPersonalCombatSupportsDeltaHealthAndTheShortContinuousTail() {
        HighlightEvidence evidence = delta.interpret(Arrays.asList(
                combat(0, "队友乙"), combat(1, "甲方玩家"), combat(2, null), combat(9, null)));
        assertEquals("unknown", evidence.lifeStateAt(0));
        assertEquals(Double.valueOf(.15), evidence.minimumHealth(1, 1));
        assertEquals("alive", evidence.lifeStateAt(2));
        assertEquals("unknown", evidence.lifeStateAt(9));
    }

    @Test public void aLingeringFeedCannotExtendProofOfLife() {
        HighlightEvidence deltaFeed = delta.interpret(Arrays.asList(
                combat(0, "甲方玩家"), combat(1, "甲方玩家"), combat(2, "甲方玩家")));
        assertEquals("unknown", deltaFeed.lifeStateAt(2));
        FeedRow row = new FeedRow();
        row.setKiller("我");
        row.setVictim("对手");
        row.setConfidence(.98f);
        Frame first = objective(0, null);
        ValorantFrameDetection hud = (ValorantFrameDetection) first.getDetection();
        hud.setOurAlive(2);
        hud.setKillFeed(Collections.singletonList(row));
        HighlightEvidence feed = valorant.interpret(Arrays.asList(first, new Frame(1, "same", hud), new Frame(2, "same", hud)));
        assertEquals("alive", feed.lifeStateAt(0));
        assertEquals("unknown", feed.lifeStateAt(2));
    }

    @Test public void lostPerspectiveDownedAndSettlementDoNotInheritLife() {
        Frame watched = combat(1, "甲方玩家");
        ((DeltaFrameDetection) watched.getDetection()).setSpectating(true);
        Frame down = combat(1, "甲方玩家");
        ((DeltaFrameDetection) down.getDetection()).setDowned(true);
        Frame result = combat(1, null);
        ((DeltaFrameDetection) result.getDetection()).setResult("撤离失败");
        Frame foreign = combat(1, "甲方玩家");
        ((DeltaFrameDetection) foreign.getDetection()).setPlayerName("队友乙");
        for (Frame invalid : Arrays.asList(watched, down, result, foreign)) {
            HighlightEvidence evidence = delta.interpret(Arrays.asList(combat(0, "甲方玩家"), invalid, combat(2, null)));
            assertNull(evidence.minimumHealth(1, 2));
        }
    }

    @Test public void confirmedClockResetCannotCreateKillsFromAnotherGame() {
        LolFrameDetection first = new LolFrameDetection();
        first.setGameTime(1000);
        first.setKills(1);
        first.setDeaths(0);
        first.setAssists(0);
        LolFrameDetection next = new LolFrameDetection();
        next.setGameTime(15);
        next.setKills(3);
        next.setDeaths(0);
        next.setAssists(0);
        HighlightEvidence result = new LolRemoteHighlightRules().interpret(Arrays.asList(
                new Frame(0, "a", first), new Frame(4, "b", first), new Frame(8, "c", next), new Frame(12, "d", next)));
        assertEquals(0, result.getObservedSelfKills());
        assertTrue(result.getEvents().stream().anyMatch(event -> "boundary".equals(event.getKind())));
    }

    @Test public void sameDefeatReappearingAfterAFeedGapIsOneKill() {
        List<Frame> frames = Arrays.asList(combat(0, "甲方玩家"), combat(4, "甲方玩家"), combat(12, "甲方玩家"));
        for (Frame frame : frames) {
            Notice defeat = ((DeltaFrameDetection) frame.getDetection()).getEvents().get(0);
            defeat.setType("defeat");
            defeat.setTarget("玩家123");
            defeat.setText(frame.getPts() == 12 ? "击败 玩家123 灭队" : "击败 玩家123");
        }
        HighlightEvidence evidence = delta.interpret(frames);
        assertEquals(1, evidence.getObservedSelfKills());
        assertEquals(1, evidence.getEvents().size());
        assertTrue(evidence.getEvents().get(0).isOutcome());
    }

    @Test public void confirmedScoreJumpRestoresOwnPerspectiveWithoutInferringVictory() {
        Frame watched = objective(0, null);
        ValorantFrameDetection spectator = (ValorantFrameDetection) watched.getDetection();
        spectator.setSpectating(true);
        spectator.setOurScore(1);
        spectator.setEnemyScore(1);
        Frame first = objective(4, null);
        Frame second = objective(8, "self");
        for (Frame frame : Arrays.asList(first, second)) {
            ValorantFrameDetection hud = (ValorantFrameDetection) frame.getDetection();
            hud.setOurScore(2);
            hud.setEnemyScore(2);
        }
        HighlightEvidence result = valorant.interpret(Arrays.asList(watched, first, second));
        assertEquals("alive", result.lifeStateAt(8));
        assertFalse(result.getEvents().stream().anyMatch(event -> "获胜".equals(event.getText())));
    }

    @Test public void missingHudCannotEraseKnownLolDeathTimer() {
        LolFrameDetection dead = new LolFrameDetection();
        dead.setDead(true);
        dead.setRespawnSeconds(12);
        LolFrameDetection missing = new LolFrameDetection();
        LolFrameDetection hp = new LolFrameDetection();
        hp.setHealth(25);
        hp.setMaxHealth(500);
        HighlightEvidence evidence = new LolRemoteHighlightRules().interpret(Arrays.asList(
                new Frame(0, "start", dead), new Frame(1, "gap", missing),
                new Frame(2, "return", hp), new Frame(13, "later", hp)));
        assertEquals("dead", evidence.lifeStateAt(2));
        assertEquals("alive", evidence.lifeStateAt(13));
    }

    @Test public void joinOnlyPressuredCombatAndTheSameRoundObjective() {
        HighlightEvidence.Event kill = RemoteHighlightRules.event("self_kill_feed", "self", "目标", 4, 3);
        kill.setDeltaKills(1);
        HighlightEvidence.Event defuse = RemoteHighlightRules.event("defusing", "self", "spike", 15, 14);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(kill, defuse), Collections.emptyList());
        assertEquals(2, evidence.actionGroups(8).size());
        kill.setPressure(true);
        assertEquals(1, evidence.actionGroups(8).size());
        defuse.setSegment(1);
        assertEquals(2, evidence.actionGroups(8).size());
        defuse.setSegment(0);
        defuse.setFirstSeen(30);
        assertEquals(2, evidence.actionGroups(8).size());
    }

    @Test public void lingeringFeedAcrossScoreChangeIsNotANewKill() {
        FeedRow row = new FeedRow();
        row.setKiller("我");
        row.setVictim("对手");
        row.setConfidence(.98f);
        List<Frame> frames = Arrays.asList(objective(0, null), objective(1, null), objective(2, null));
        for (Frame frame : frames) {
            ValorantFrameDetection hud = (ValorantFrameDetection) frame.getDetection();
            hud.setOurScore(frame.getPts() == 0 ? 1 : 2);
            hud.setEnemyScore(1);
            hud.setOurAlive(1);
            hud.setKillFeed(Collections.singletonList(row));
        }
        HighlightEvidence evidence = valorant.interpret(frames);
        assertEquals(1, evidence.getObservedSelfKills());
        assertEquals("unknown", evidence.lifeStateAt(2));
    }

    @Test public void resultNeedsConsistentScoreAndCannotConfirmTheNextRound() {
        Frame start = objective(0, "self");
        Frame finish = objective(1, null);
        Frame next = objective(2, null);
        for (Frame frame : Arrays.asList(start, finish, next)) {
            ValorantFrameDetection hud = (ValorantFrameDetection) frame.getDetection();
            hud.setOurScore(frame == start ? 4 : 5);
            hud.setEnemyScore(3);
        }
        HighlightEvidence seen = valorant.interpret(Arrays.asList(start, finish, next));
        assertEquals("alive", seen.lifeStateAt(1));
        assertEquals("unknown", seen.lifeStateAt(2));
        assertTrue(seen.getEvents().stream().anyMatch(e -> "获胜".equals(e.getText())));
        ((ValorantFrameDetection) finish.getDetection()).setRoundResult("落败");
        assertFalse(valorant.interpret(Arrays.asList(start, finish, next)).getEvents().stream()
                .anyMatch(e -> "获胜".equals(e.getText())));
    }

    private Frame objective(int second, String actor) {
        ValorantFrameDetection frame = new ValorantFrameDetection();
        frame.setHealth(18);
        frame.setDefusing(actor != null);
        frame.setDefuseActor(actor);
        frame.setKillFeed(Collections.emptyList());
        return new Frame(second, "objective", frame);
    }

    private Frame combat(int second, String actor) {
        DeltaFrameDetection frame = new DeltaFrameDetection();
        frame.setPlayerName("甲方玩家");
        frame.setHealth(12);
        frame.setMaxHealth(80);
        Notice notice = new Notice();
        notice.setType("knockdown");
        notice.setActor(actor);
        notice.setTarget("敌方丙");
        notice.setText("击倒");
        frame.setEvents(actor == null ? Collections.emptyList() : Collections.singletonList(notice));
        return new Frame(second, "combat", frame);
    }
}
