package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.GameFrameDetection.*;
import static org.junit.Assert.*;

import com.sh.engine.processor.plugin.highlight.delta.DeltaRemoteHighlightRules;
import com.sh.engine.processor.plugin.highlight.lol.LolRemoteHighlightRules;
import com.sh.engine.processor.plugin.highlight.valorant.ValorantRemoteHighlightRules;

import org.junit.Test;

import java.util.*;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;

public class RemoteGameRulesTest {
    @Test public void deltaOperatorHudConfirmsOnlyAMatchingFeedDuringTheSameContinuousSession() {
        Frame first = delta(0, "匿名玩家#271", false, notice("defeat", "玩家#394", "玩家#271"));
        Frame second = delta(1, "玩家271", false, notice("defeat", "玩家#827", "玩家271"));
        Frame other = delta(2, "玩家271", false, notice("defeat", "玩家#719", "玩家452"));
        for (Frame frame : Arrays.asList(first, second, other)) {
            ((DeltaFrameDetection) frame.getDetection()).setOperatorHud(true);
        }
        // 长时间没有 HUD 后，旧编号未重新核实；已登记的名字仍然有效。
        HighlightEvidence observed = new DeltaRemoteHighlightRules("注册昵称").interpret(Arrays.asList(
                first, second, other, delta(6, null, false), delta(10, null, false),
                delta(14, "玩家271", false, notice("defeat", "玩家#852", "玩家271")),
                delta(18, "注册昵称", false, notice("defeat", "玩家#853", "注册昵称"))));
        assertEquals("unknown", observed.getEvents().get(0).getActor());
        assertEquals("self", observed.getEvents().get(1).getActor());
        assertEquals("271", observed.getEvents().get(1).getSelfId());
        assertEquals("unknown", observed.getEvents().get(2).getActor());
        assertEquals("unknown", observed.getEvents().get(3).getActor());
        assertEquals("self", observed.getEvents().get(4).getActor());
        assertEquals(2, observed.getObservedSelfKills());

        // 读到其他人的 HUD 也不能延长原匿名身份的有效期。
        assertEquals(1, new DeltaRemoteHighlightRules("注册昵称").interpret(Arrays.asList(first, second,
                delta(5, "玩家452", false), delta(9, "玩家452", false),
                delta(13, "玩家271", false, notice("defeat", "玩家#852", "玩家271")))).getObservedSelfKills());
    }

    @Test public void deltaSpectatorControlsOverrideOperatorTextAndClearUnconfirmedAliases() {
        Frame active = delta(0, "玩家#512", false);
        Frame watching = delta(1, "玩家#512", true, notice("defeat", "玩家#718", "玩家512"));
        Frame returned = delta(2, "玩家#512", false, notice("defeat", "玩家#719", "玩家512"));
        Frame later = delta(3, "玩家#512", false, notice("defeat", "玩家#720", "玩家512"));
        for (Frame frame : Arrays.asList(active, watching, returned, later)) {
            ((DeltaFrameDetection) frame.getDetection()).setOperatorHud(true);
        }
        HighlightEvidence result = new DeltaRemoteHighlightRules("登记名称").interpret(Arrays.asList(active, watching, returned, later));
        assertEquals(0, result.getObservedSelfKills());
        assertTrue(result.getEvents().stream().allMatch(e -> "spectated".equals(e.getActor())));

        Frame settlement = delta(1.5, null, false);
        ((DeltaFrameDetection) settlement.getDetection()).setResult("撤离失败");
        HighlightEvidence next = new DeltaRemoteHighlightRules("登记名称").observe(
                Arrays.asList(active, watching, settlement, returned, later), true);
        assertEquals(1, next.getObservedSelfKills());
    }

    @Test public void deltaForeignHudAloneIsUnknownAndNpcDoesNotTriggerCombat() {
        HighlightEvidence evidence = new DeltaRemoteHighlightRules("旧昵称").interpret(Arrays.asList(
                delta(0, "玩家#321", false),
                delta(1, "玩家#321", false, notice("defeat", "玩家#852", "玩家#321")),
                delta(2, "玩家#321", false, notice("defeat", "巡逻士兵", null), notice("defeat", "守卫", null))));
        assertEquals(1, evidence.getEvents().size());
        assertTrue(evidence.getEvents().get(0).isWeak());
    }

    @Test public void deltaSingleFrameHealthErrorsCannotCreatePressureOrRecovery() {
        HighlightEvidence evidence = new DeltaRemoteHighlightRules("本方甲").interpret(Arrays.asList(
                deltaHealth(0, "本方甲", 100, 100), deltaHealth(1, "本方甲", 100, 400),
                deltaHealth(2, "本方甲", 100, 100), deltaHealth(3, "本方甲", 10, 100), deltaHealth(4, "本方甲", 100, 100),
                deltaHealth(5, "本方甲", 88, 100), deltaHealth(10, "本方甲", 8, 100), deltaHealth(11, "本方甲", 100, 168),
                deltaHealth(13, "本方甲", 100, 100), deltaHealth(16, "本方甲", 12, 100), deltaHealth(17, "本方甲", 9, 100)));
        assertEquals(1, evidence.getEvents().size());
        assertEquals(16, evidence.getEvents().get(0).getFirstSeen(), 0);
    }

    @Test public void unknownNoticeDoesNotSuppressConfirmedTargetOrDoubleCountItsFinish() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, "测试主播甲", false, notice("knockdown", "测试对手乙", null)),
                delta(4, "测试主播甲", false, notice("knockdown", "测试对手乙", "测试主播甲")),
                delta(8, "测试主播甲", false, notice("defeat", "测试对手乙", "测试主播甲"))));
        assertTrue(result.getEvents().get(0).isWeak());
        assertEquals(1, result.getEvents().get(1).getTargets());
        assertEquals(0, result.getEvents().get(2).getTargets());
    }

    @Test public void deltaOwnHealthTracksDamageWithoutTreatingResidualPositiveHealthAsAlive() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                deltaHealth(0, "测试主播甲", 100, 100),
                deltaHealth(1, "测试主播甲", 59, 100),
                deltaHealth(2, "测试主播甲", 16, 90)));
        assertEquals(3, result.getLifeObservations().size());
        assertEquals(Integer.valueOf(59), result.getLifeObservations().get(1).getHealth());
        assertEquals(Integer.valueOf(90), result.getLifeObservations().get(2).getMaximumHealth());
        assertEquals(LifeState.UNKNOWN, result.getLifeObservations().get(2).getState());
        assertEquals(0, result.getObservedSelfKills());
    }

    @Test public void deltaForeignHudAndOtherScreenFractionsDoNotBecomeOwnHealth() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                deltaHealth(0, "测试队友乙", 59, 100),
                delta(1, "测试主播甲", false),
                delta(2, "测试主播甲", false),
                delta(3, "测试主播甲", false)));
        assertTrue(result.getLifeObservations().isEmpty());
    }

    @Test public void deltaRewardSuffixDoesNotHideARealResultOrBecomePartOfTheOpponentName() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, "测试主播甲", false),
                delta(1, "测试主播甲", false, notice("defeat", "测试对手乙", "测试主播甲"))));
        assertEquals(1, result.getEvents().size());
        assertEquals("测试对手乙", result.getEvents().get(0).getTarget());
        assertEquals("self", result.getEvents().get(0).getActor());
        assertEquals(0, result.getObservedSelfKills());
    }

    @Test public void deltaDoesNotBootstrapStreamerIdentityFromAnAlreadySpectatedHud() {
        HighlightEvidence result = new DeltaRemoteHighlightRules(null).interpret(Arrays.asList(
                delta(0, "测试队友乙", false),
                delta(1, "测试队友乙", false, notice("knockdown", "测试对手丙", null))));
        assertEquals("unknown", result.getEvents().get(0).getActor());
        assertNull(result.getEvents().get(0).getSelfId());
        assertFalse(result.getBlockedIntervals().isEmpty());
    }

    @Test public void deltaLobbyWithVerifiedTaskIdentityIsNotMistakenForSpectating() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, null, false), delta(1, null, false)));
        assertTrue(result.getBlockedIntervals().isEmpty()); assertTrue(result.getEvents().isEmpty());
        assertEquals(0, result.getObservedSelfKills());
    }

    @Test public void deltaNamedHudAndSeparatedSameRowFeedConfirmPerspectiveWithoutInventingPlayerCounts() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, "测试主播甲", false),
                delta(1, "测试主播甲", false, notice("defeat", "测试对手乙", "测试主播甲"))));
        Event event = result.getEvents().get(0);
        assertEquals("self", event.getActor()); assertEquals("测试主播甲", event.getSelfId());
        assertEquals("测试对手乙", event.getTarget());
        assertEquals(0, result.getObservedSelfKills());
    }

    @Test public void deltaDoesNotJoinAdjacentFeedRowsOrAttributeAnotherHudToTheStreamer() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, "测试主播甲", false),
                delta(1, "测试主播甲", false, notice("knockdown", "测试对手乙", null)),
                delta(2, "测试队友丙", false),
                delta(3, "测试队友丙", false, notice("knockdown", "测试对手丁", "测试队友丙"))));
        assertEquals("unknown", result.getEvents().get(0).getActor());
        assertEquals("unknown", result.getEvents().get(1).getActor());
        assertFalse(result.getEvents().get(1).isEligibleSelf());
    }

    @Test public void deltaAdjacentButtonsAndPromotionCannotOverwriteTheHudPlayerAtBoxEdges() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, "测试主播甲", false),
                delta(1, "测试主播甲", false, notice("knockdown", "测试对手乙", "测试主播甲"))));
        assertTrue(result.getBlockedIntervals().isEmpty());
        assertEquals("self", result.getEvents().get(0).getActor());
        assertEquals("测试主播甲", result.getEvents().get(0).getSelfId());
    }

    @Test public void deltaTransientHudTyposDoNotLatchSpectatingOrConfirmForeignResults() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, "测试主播甲", false), delta(1, "测试主播甲", false),
                delta(2, "测试主摊甲", false, notice("knockdown", "测试对手乙", "测试主摊甲")),
                delta(3, "测试王播甲", false), delta(4, "测试主播甲", false),
                delta(5, "测试主播甲", false, notice("knockdown", "测试对手丙", "测试主播甲"))));
        assertTrue(result.getBlockedIntervals().isEmpty());
        assertEquals("unknown", result.getEvents().get(0).getActor());
        assertEquals("self", result.getEvents().get(1).getActor());
    }

    @Test public void deltaRescueAndEliminationControlsDoNotProveASpectatorCamera() {
        HighlightEvidence result = new DeltaRemoteHighlightRules("测试主播甲").interpret(Arrays.asList(
                delta(0, "测试主播甲", false), delta(1, "测试主播甲", false),
                delta(2, null, false),
                delta(3, null, false)));
        assertTrue(result.getBlockedIntervals().isEmpty()); assertEquals(0, result.getObservedSelfKills());
    }

    @Test public void lolDeathCountdownDoesNotBecomeAliveBecausePostDeathHealthIsPositive() {
        HighlightEvidence evidence = new LolRemoteHighlightRules().interpret(Arrays.asList(
                life(0, 500, 1000, null),
                life(1, 4, 1120, 14),
                life(2, 6, 1120, null)));
        assertEquals("dead", evidence.lifeStateAt(1)); assertEquals("dead", evidence.lifeStateAt(2));
        assertNull(evidence.minimumHealth(1, 2)); assertEquals(.5, evidence.minimumHealth(0, 0), 0);
    }

    @Test public void lolIgnoresTargetHealthAndDeathWordsOutsideOwnHud() {
        HighlightEvidence evidence = new LolRemoteHighlightRules().interpret(Collections.singletonList(life(0, 500, 1000, null)));
        assertEquals("alive", evidence.lifeStateAt(0)); assertEquals(.5, evidence.minimumHealth(0, 0), 0);
    }

    @Test
    public void deltaSeparatesOwnKnockdownFromSpectatedTeammate() {
        List<Frame> frames =
                Arrays.asList(
                        delta(0, "匿名玩家#670", false),
                        delta(1, "匿名玩家#670", false, notice("knockdown", "匿名玩家#271", "匿名玩家#670")),
                        delta(2, null, true),
                        delta(3, null, true, notice("knockdown", "匿名玩家#108", "匿名玩家#123")),
                        delta(4, null, true, notice("knockdown", "匿名玩家#108", null)));
        HighlightEvidence result =
                new DeltaRemoteHighlightRules("匿名玩家#670").interpret(frames);
        List<Event> events = result.getEvents();
        assertEquals(2, events.size());
        assertEquals("self", events.get(0).getActor());
        assertEquals("271", events.get(0).getTarget());
        assertEquals("spectated", events.get(1).getActor());
        assertEquals("108", events.get(1).getTarget());
        assertEquals(4, events.get(1).getLastSeen(), 0);
        assertFalse(result.getBlockedIntervals().isEmpty());
    }

    @Test
    public void missingSpectatorTextCannotReplaceEstablishedSelfIdentity() {
        List<Frame> frames =
                Arrays.asList(
                        delta(0, "匿名玩家#500", false),
                        delta(1, "匿名玩家#500", false),
                        delta(2, "匿名玩家#777", true),
                        delta(3, "匿名玩家#777", false),
                        delta(4, "匿名玩家#777", false),
                        delta(30, "匿名玩家#777", false, notice("knockdown", "匿名玩家#888", "匿名玩家#777")));
        HighlightEvidence result = new DeltaRemoteHighlightRules("匿名玩家#500").interpret(frames);
        Event event = result.getEvents().get(0);
        assertEquals("500", event.getSelfId());
        assertEquals("spectated", event.getActor());
        assertEquals(
                31,
                result.getBlockedIntervals().get(0).getEnd(),
                0);
    }

    @Test
    public void deltaOnlyRestoresOriginalSelfAfterTwoMatchingHudFrames() {
        HighlightEvidence result =
                new DeltaRemoteHighlightRules("匿名玩家#500")
                        .interpret(
                                Arrays.asList(
                                        delta(0, "匿名玩家#500", false),
                                        delta(1, "匿名玩家#500", false),
                                        delta(2, "匿名玩家#777", true),
                                        delta(3, "匿名玩家#500", false, notice("knockdown", "匿名玩家#888", "匿名玩家#500")),
                                        delta(4, "匿名玩家#500", false, notice("knockdown", "匿名玩家#999", "匿名玩家#500"))));
        List<Event> events = result.getEvents();
        assertEquals("spectated", events.get(0).getActor());
        assertEquals("self", events.get(1).getActor());
        assertEquals("500", events.get(1).getSelfId());
    }

    @Test
    public void valorantAdjacentRowsDoNotMixSelfKillWithSelfDeath() {
        HighlightEvidence result =
                new ValorantRemoteHighlightRules()
                        .interpret(
                                Collections.singletonList(
                                        valorant(0, false, null, feed("我", "对手甲"), feed("对手乙", "我"))));
        List<Event> events = result.getEvents();
        assertEquals(2, events.size());
        assertEquals("对手甲", events.get(0).getTarget());
        assertEquals(1, result.getObservedSelfKills()); assertEquals(1, result.getObservedSelfDeaths());
        assertFalse(events.get(1).getEligible());
    }

    @Test public void valorantPersistentFeedSurvivesWeaponNoiseAndBriefOcrGapsWithoutInflatingKills() {
        HighlightEvidence result = new ValorantRemoteHighlightRules()
                .interpret(Arrays.asList(
                        valorant(10, false, null, feed("我", "对手甲")),
                        valorant(12, false, null, feed("我", "对手甲")),
                        valorant(14, false, null, feed("我", "对手甲"), feed("我", "对手乙")),
                        valorant(18, false, null, feed("我", "对手甲"), feed("我", "对手乙")),
                        valorant(22, false, null, feed("我", "对手乙"))));
        assertEquals(2, result.getObservedSelfKills()); assertEquals(2, result.getEvents().size());
        assertEquals(18, result.getEvents().get(0).getLastSeen(), 0);
        assertEquals(22, result.getEvents().get(1).getLastSeen(), 0);
    }

    @Test public void valorantTwoVisibleRowsForTheSameOpponentPreserveARepeatedKillAndLaterRounds() {
        HighlightEvidence result = new ValorantRemoteHighlightRules()
                .interpret(Arrays.asList(
                        valorant(10, false, null, feed("我", "对手甲")),
                        valorant(12, false, null, feed("我", "对手甲"), feed("我", "对手甲")),
                        valorant(14, false, null, feed("我", "对手甲")),
                        valorant(18, false, null, feed("我", "对手甲")),
                        valorant(40, false, null, feed("我", "对手甲"))));
        assertEquals(3, result.getObservedSelfKills()); assertEquals(3, result.getEvents().size());
        assertEquals(12, result.getEvents().get(1).getFirstSeen(), 0);
        assertEquals(40, result.getEvents().get(2).getFirstSeen(), 0);
    }

    @Test public void valorantSingleFrameTruncationCannotAddAnotherKillBeforeAStableName() {
        HighlightEvidence result = new ValorantRemoteHighlightRules()
                .interpret(Arrays.asList(valorant(10, false, null, feed("我", "甲")),
                        valorant(11, false, null, feed("我", "对手甲")), valorant(12, false, null, feed("我", "对手甲"))));
        assertEquals(1, result.getObservedSelfKills());
        assertEquals(2, result.getEvents().size());
        assertEquals("甲", result.getEvents().get(0).getTarget());
        assertFalse(result.getEvents().get(0).getEligible());
    }

    @Test public void valorantCoVisibleOrStableSimilarNamesRemainDistinct() {
        HighlightEvidence visible = new ValorantRemoteHighlightRules()
                .interpret(Arrays.asList(valorant(10, false, null, feed("我", "甲"), feed("我", "对手甲")),
                        valorant(11, false, null, feed("我", "对手甲"))));
        assertEquals(2, visible.getObservedSelfKills());
        HighlightEvidence stable = new ValorantRemoteHighlightRules()
                .interpret(Arrays.asList(valorant(10, false, null, feed("我", "甲")), valorant(11, false, null, feed("我", "甲")),
                        valorant(12, false, null, feed("我", "对手甲")), valorant(13, false, null, feed("我", "对手甲"))));
        assertEquals(2, stable.getObservedSelfKills());
    }

    @Test public void valorantDelayedAceRequiresItsWinnerLabelAndDoesNotAddKills() {
        List<Frame> frames = Arrays.asList(valorant(10, false, null, feed("我", "对手甲"), feed("我", "对手乙"), feed("我", "对手丙"), feed("我", "对手丁"), feed("我", "对手戊")),
                valorant(18, false, true),
                valorant(19, false, true));
        HighlightEvidence result = new ValorantRemoteHighlightRules().interpret(frames);
        result.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        assertEquals(5, result.getObservedSelfKills()); assertEquals(5, result.confirmedCombo(0, 25));
        Event badge = result.getEvents().get(result.getEvents().size() - 1);
        assertEquals("combo_notice", badge.getKind()); assertEquals("self", badge.getActor());
        assertEquals(19, badge.getLastSeen(), 0); assertNull(badge.getDeltaKills());
        frames = Arrays.asList(frames.get(0), valorant(25, false, false));
        HighlightEvidence late = new ValorantRemoteHighlightRules().interpret(frames);
        late.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        assertEquals(0, late.confirmedCombo(0, 30));
        List<Frame> otherWinner = Arrays.asList(frames.get(0), valorant(11, false, false));
        HighlightEvidence other = new ValorantRemoteHighlightRules().interpret(otherWinner);
        other.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        assertEquals(0, other.confirmedCombo(0, 30));
    }

    @Test public void valorantTeamAceAndOffCenterTextCannotBeClaimedAsSelfAce() {
        HighlightEvidence team = new ValorantRemoteHighlightRules()
                .interpret(Collections.singletonList(valorant(10, false, false)));
        team.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        assertEquals(0, team.confirmedCombo(0, 20)); assertTrue(team.actionGroups(30).isEmpty());
        HighlightEvidence elsewhere = new ValorantRemoteHighlightRules()
                .interpret(Collections.singletonList(valorant(10, false, null)));
        assertTrue(elsewhere.getEvents().isEmpty());
    }

    @Test
    public void valorantDeathsOtherRowsAndSpectatorFramesCannotProduceSelfKill() {
        HighlightEvidence result =
                new ValorantRemoteHighlightRules()
                        .interpret(
                                Arrays.asList(
                                        valorant(0, false, null, feed("对手甲", "我")),
                                        valorant(1, false, null),
                                        valorant(2, true, null, feed("我", "对手丁"))));
        assertEquals(0, result.getObservedSelfKills()); assertEquals(1, result.getObservedSelfDeaths());
        assertEquals("self_death_feed", result.getEvents().get(0).getKind());
        assertFalse(result.getBlockedIntervals().isEmpty());
    }

    @Test
    public void deltaCenterNoticeAloneDoesNotProveOwnership() {
        HighlightEvidence result =
                new DeltaRemoteHighlightRules("匿名玩家#670")
                        .interpret(
                                Arrays.asList(
                                        delta(0, "匿名玩家#670", false),
                                        delta(1, "匿名玩家#670", false, notice("knockdown", "匿名玩家#271", null))));
        assertEquals("unknown", result.getEvents().get(0).getActor());
    }

    @Test
    public void lolDoesNotTurnAssistIntoKillAndIgnoresScoreboard() {
        HighlightEvidence result =
                new LolRemoteHighlightRules()
                        .interpret(
                                Arrays.asList(
                                        lol(0, 16, 10, 11),
                                        lol(1, 16, 10, 11),
                                        lol(2, null, null, null),
                                        lol(3, 16, 10, 12),
                                        lol(4, 16, 10, 12)));
        assertEquals(1, result.getEvents().size());
        Event event = result.getEvents().get(0);
        assertEquals(Integer.valueOf(0), event.getDeltaKills());
        assertEquals(Integer.valueOf(1), event.getDeltaAssists());
    }

    @Test public void lolRetainsDeathEvidenceWithoutTreatingItAsAHighlightEvent() {
        HighlightEvidence evidence = new LolRemoteHighlightRules().interpret(Arrays.asList(
                lol(0, 1, 0, 0), lol(1, 1, 0, 0),
                lol(2, 1, 1, 0), lol(3, 1, 1, 0),
                lol(4, 2, 1, 0), lol(5, 2, 1, 0)));
        assertEquals(2, evidence.getEvents().size());
        Event death = evidence.getEvents().get(0);
        assertEquals("self_kda_death_gain", death.getKind());
        assertFalse(death.getEligible());
        assertEquals(Integer.valueOf(1), death.getDeltaDeaths());
        Event kill = evidence.getEvents().get(1);
        assertTrue(kill.getEligible());
        assertEquals(Integer.valueOf(1), kill.getDeltaKills());
        assertEquals(Integer.valueOf(0), kill.getDeltaDeaths());
    }

    @Test public void lolSimultaneousKillAndDeathKeepsBothDeltasForOutcomeReview() {
        List<Event> events = new LolRemoteHighlightRules().interpret(Arrays.asList(
                lol(0, 1, 0, 0), lol(1, 1, 0, 0),
                lol(2, 2, 1, 0), lol(3, 2, 1, 0))).getEvents();
        assertEquals(1, events.size());
        assertEquals(Integer.valueOf(1), events.get(0).getDeltaKills());
        assertEquals(Integer.valueOf(1), events.get(0).getDeltaDeaths());
    }

    @Test
    public void lolMissingHudKeepsTheLastObservedUnchangedTime() {
        List<Frame> frames = new ArrayList<>();
        frames.add(lol(0, 2, 0, 0));
        frames.add(lol(1, 2, 0, 0));
        for (int second = 2; second < 20; second++) {
            frames.add(lol(second, null, null, null));
        }
        frames.add(lol(20, 3, 0, 0));
        frames.add(lol(21, 3, 0, 0));
        List<Event> events = new LolRemoteHighlightRules().interpret(frames).getEvents();
        assertEquals(1, events.size());
        assertEquals(20, events.get(0).getFirstSeen(), 0);
        assertEquals(1, events.get(0).getLastAbsent(), 0);
    }

    @Test
    public void lolStableHudConfirmationCannotBridgeMissingFrames() {
        HighlightEvidence evidence = new LolRemoteHighlightRules().interpret(Arrays.asList(
                lol(0, 2, 0, 0),
                lol(1, 2, 0, 0),
                lol(2, 3, 0, 0), lol(3, null, null, null),
                lol(4, 3, 0, 0)));
        assertTrue(evidence.getEvents().isEmpty());
    }

    @Test
    public void independentLolCandidatesDoNotBridgeUnseenKills() {
        LolRemoteHighlightRules rules = new LolRemoteHighlightRules();
        assertTrue(
                rules.interpret(
                                Arrays.asList(
                                        lol(0, 2, 0, 0),
                                        lol(1, 2, 0, 0)))
                        .getEvents()
                        .isEmpty());
        assertTrue(
                rules.interpret(
                                Arrays.asList(
                                        lol(0, 4, 0, 0),
                                        lol(1, 4, 0, 0)))
                        .getEvents()
                        .isEmpty());
    }

    @Test(expected = IllegalArgumentException.class)
    public void frameRejectsNonFiniteMediaTime() {
        new Frame(Double.NaN, "fixture", null);
    }

    @Test(expected = UnsupportedOperationException.class)
    public void detectionKeepsIndependentReadOnlyRows() {
        List<Integer> labels = new ArrayList<>(Arrays.asList(4, 5));
        LolFrameDetection detection = new LolFrameDetection();
        detection.setKillFeed(Collections.singletonList(labels));
        labels.clear();
        assertEquals(Arrays.asList(4, 5), detection.getKillFeed().get(0));
        detection.getKillFeed().get(0).clear();
    }

    private static Frame lol(double pts, Integer kills, Integer deaths, Integer assists) {
        LolFrameDetection detection = new LolFrameDetection();
        detection.setKills(kills);
        detection.setDeaths(deaths);
        detection.setAssists(assists);
        return new Frame(pts, "fixture", detection);
    }

    private static Frame life(double pts, int health, int maxHealth, Integer timer) {
        LolFrameDetection detection = new LolFrameDetection();
        detection.setHealth(health);
        detection.setMaxHealth(maxHealth);
        detection.setDead(timer != null);
        detection.setRespawnSeconds(timer);
        return new Frame(pts, "fixture", detection);
    }

    private static Frame valorant(double pts, boolean spectator, Boolean selfAce, FeedRow... rows) {
        ValorantFrameDetection detection = new ValorantFrameDetection();
        detection.setSpectating(spectator);
        detection.setAce(selfAce != null);
        detection.setSelfAce(selfAce);
        detection.setKillFeed(Arrays.asList(rows));
        return new Frame(pts, "fixture", detection);
    }

    private static FeedRow feed(String killer, String victim) {
        FeedRow row = new FeedRow();
        row.setKiller(killer);
        row.setVictim(victim);
        row.setConfidence(.99f);
        return row;
    }

    private static Frame delta(double pts, String hud, boolean spectator, Notice... events) {
        DeltaFrameDetection detection = new DeltaFrameDetection();
        detection.setPlayerName(hud);
        detection.setSpectating(spectator);
        detection.setEvents(Arrays.asList(events));
        return new Frame(pts, "fixture", detection);
    }

    private static Frame deltaHealth(double pts, String hud, int health, int maximum) {
        Frame frame = delta(pts, hud, false);
        DeltaFrameDetection detection = (DeltaFrameDetection) frame.getDetection();
        detection.setHealth(health);
        detection.setMaxHealth(maximum);
        return frame;
    }

    private static Notice notice(String type, String target, String actor) {
        Notice notice = new Notice();
        notice.setType(type);
        notice.setTarget(target);
        notice.setActor(actor);
        notice.setText(type + target);
        return notice;
    }

    /** 采样没有拍到换手的间隙时，进度条连续也应保留执行者变化。 */
    @Test public void consecutiveDefuseFramesKeepOnlyActorChanges() {
        List<Frame> scene = Arrays.asList(valorant(1, false, null), valorant(2, false, null),
                valorant(3, false, null), valorant(4, false, null));
        for (Frame frame : scene) {
            ValorantFrameDetection detection = (ValorantFrameDetection) frame.getDetection();
            detection.setDefusing(true);
            detection.setDefuseActor(frame.getPts() < 3 ? "self" : "teammate");
        }
        List<Event> events = new ValorantRemoteHighlightRules().interpret(scene).getEvents();
        assertEquals(2, events.size());
        assertEquals("self", events.get(0).getActor());
        assertEquals("teammate", events.get(1).getActor());
        assertEquals(3, events.get(1).getFirstSeen(), 0);
    }

    private boolean revived(HighlightEvidence evidence) {
        return evidence.getEvents().stream().anyMatch(row -> row.getEnemyAliveBefore() != null);
    }

    /** 队友、跨局、头像冲突、只有一帧、人数冲突时都不能写成重复击杀。 */
    @Test public void revivalRequiresConsistentFramesAndNearestBoard() {
        Frame board = valorant(1, false, null), prior = valorant(2, false, null);
        Frame icon = valorant(3, false, null, feed("我", "甲乙"));
        Frame rows = valorant(4, false, null, feed("我", "丙乙"), feed("我", "丁"));
        ValorantFrameDetection previous = (ValorantFrameDetection) prior.getDetection();
        ValorantFrameDetection first = (ValorantFrameDetection) icon.getDetection();
        ValorantFrameDetection last = (ValorantFrameDetection) rows.getDetection();
        ((ValorantFrameDetection) board.getDetection()).setEnemyAlive(2);
        first.setReviveHash(15L);
        last.setReviveHash(31L);
        last.setRepeatKills(3);
        last.setEnemyAlive(0);
        List<Frame> scene = Arrays.asList(board, prior, icon, rows);
        ValorantRemoteHighlightRules rules = new ValorantRemoteHighlightRules();
        HighlightEvidence verified = rules.interpret(scene);
        assertEquals(Integer.valueOf(2), verified.getEvents().get(1).getEnemyAliveBefore());
        assertEquals(3, verified.getObservedSelfKills());
        last.setEnemyAlive(1);
        assertFalse(revived(rules.interpret(scene)));
        last.setEnemyAlive(0);
        assertFalse(revived(rules.observe(scene, true)));
        assertFalse(revived(rules.interpret(Arrays.asList(board, rows))));
        previous.setEnemyAlive(1);
        assertFalse(revived(rules.interpret(scene)));
        previous.setEnemyAlive(2);
        first.setReviveHash(-1L);
        assertFalse(revived(rules.interpret(scene)));
        first.setReviveHash(15L);
        last.setRepeatKills(null);
        assertFalse(revived(rules.interpret(scene)));
        last.setRepeatKills(3);
        first.setOurScore(3); first.setEnemyScore(4);
        last.setOurScore(4); last.setEnemyScore(4);
        assertFalse(revived(rules.interpret(scene)));
        first.setSpectating(true);
        assertFalse(revived(rules.interpret(scene)));
    }

    /** 仅补齐紧接出现的同一次结算，不借用观战、下一局或其他结果。 */
    @Test public void settlementCauseUsesOnlyContinuousResult() {
        Frame start = delta(3, "测试主播甲", false), later = delta(4, "测试主播甲", false);
        ((DeltaFrameDetection) start.getDetection()).setResult("撤离失败");
        DeltaFrameDetection detail = (DeltaFrameDetection) later.getDetection();
        detail.setResult("撤离失败");
        detail.setEliminationReason("载具撞击");
        DeltaRemoteHighlightRules rules = new DeltaRemoteHighlightRules("测试主播甲");
        HighlightEvidence evidence = rules.interpret(Arrays.asList(start, later));
        assertEquals(2, evidence.getEvents().size());
        assertEquals(4, evidence.getEvents().get(0).getFirstSeen(), 0);
        assertEquals("载具撞击", evidence.getEvents().get(0).getEliminationReason());
        assertNull(rules.interpret(Arrays.asList(start, delta(3.5, "测试主播甲", false), later))
                .getEvents().get(0).getEliminationReason());
        detail.setSpectating(true);
        assertNull(rules.interpret(Arrays.asList(start, later)).getEvents().get(0).getEliminationReason());
        detail.setSpectating(false);
        detail.setResult("棋差一着");
        assertNull(rules.interpret(Arrays.asList(start, later)).getEvents().get(0).getEliminationReason());
    }
}
