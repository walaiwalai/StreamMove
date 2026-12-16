package com.sh.engine.model.highlight.core;

import com.sh.engine.model.asr.AsrSegment;
import com.sh.engine.model.highlight.VideoInterval;
import com.sh.engine.model.highlight.core.HighlightClipReview.*;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;
import com.sh.engine.processor.plugin.highlight.HighlightHeadlineWriter;
import com.sh.engine.processor.plugin.highlight.RemoteHighlightRules;
import com.sh.engine.constant.HighlightGame;
import org.junit.Test;
import java.io.File;
import java.io.IOException;
import java.util.*;
import static org.junit.Assert.*;

public class HighlightClipReviewTest {
    @Test public void explicitOwnDelayedComboKeepsTheResultWithoutRequiringAModelInventedCount() throws Exception {
        HighlightEvidence old = evidence(5, 0, Collections.emptyList());
        List<Event> events = new ArrayList<>(old.getEvents());
        Event result = RemoteHighlightRules.event("combo_notice", "self", "round", 18, 17);
        result.setComboSize(5); events.add(result);
        HighlightEvidence observed = new HighlightEvidence(events, Collections.emptyList());
        observed.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview template = result(observed, Kind.MULTI_KILL, "unknown", 0, 20);
        Decision raw = template.getDecision(); raw.setEndEvidenceId("raw-end");
        raw.setEvidenceIds(Arrays.asList("start", "core", "raw-end")); raw.getAction().setEvidenceIds(raw.getEvidenceIds());
        raw.getLifeStates().get(1).setEvidenceId("raw-end");
        Map<String, ImageEvidence> images = new LinkedHashMap<>(template.getInputIndex());
        images.put("raw-end", new ImageEvidence(10, "image", "digest"));
        images.put("official", new ImageEvidence(18, "image", "digest"));
        HighlightClipReview complete = new HighlightClipReview(template.getSource(), raw, observed, images, "action-001");
        assertEquals("raw-end", complete.getDecision().getEndEvidenceId()); assertNull(raw.getComboEvidenceId());
        assertEquals(19, complete.getEnd(), 0); assertEquals("五杀", complete.headlineKeyword());
        try {
            complete.withOutputIntervals(Collections.singletonList(new VideoInterval(template.getSource(), 0, 11)));
            fail("Delayed official result removed");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("complete source evidence")); }
    }

    @Test public void pureDialogueKeepsCompleteUtterancesAndSkipsTheWaitWithoutBorrowingGapFacts() throws Exception {
        HighlightClipReview dialogue = dialogue();
        assertTrue(dialogue.isAccepted()); assertTrue(dialogue.isDialogueDriven());
        assertEquals(2, dialogue.getOutputIntervals().size());
        assertEquals(1, dialogue.getOutputIntervals().get(0).getSecondFromVideoStart(), 0);
        assertEquals(6, dialogue.getOutputIntervals().get(0).getSecondToVideoEnd(), 0);
        assertEquals(27, dialogue.getOutputIntervals().get(1).getSecondFromVideoStart(), 0);
        assertEquals(32, dialogue.getOutputIntervals().get(1).getSecondToVideoEnd(), 0);
        assertEquals(10, dialogue.getOutputDuration(), 0);
        assertEquals(3, dialogue.outputEvidence().getSpeechEvidence().size());
        assertFalse(dialogue.outputEvidence().getSpeechEvidence().stream().anyMatch(row -> row.getText().contains("REMOVED")));
        assertTrue(dialogue.outputEvidence().getChat().isEmpty());
        assertEquals(0, dialogue.outputEvidence().getObservedSelfKills());
        assertEquals("unknown", dialogue.getDecision().getActor());
        HighlightReviewPolicy policy = HighlightReviewPolicy.forGame(HighlightGame.LOL); policy.setMaxClipSeconds(12);
        policy.setMaxTotalSeconds(12); assertTrue(dialogue.fits(policy));
        assertTrue(dialogue.fits(policy));
        HighlightClipReview gap = result(dialogue.getEvidence(), Kind.MECHANICAL_OUTPLAY, "unknown", 10, 15);
        assertFalse(dialogue.overlaps(gap));
        List<VideoInterval> returned = dialogue.getOutputIntervals(); returned.get(0).setSecondFromVideoStart(0);
        assertEquals(1, dialogue.getOutputIntervals().get(0).getSecondFromVideoStart(), 0);
    }

    @Test public void dialogueMustRetainBothOriginalSidesOfItsSourceRelationship() throws Exception {
        HighlightClipReview valid = dialogue(); Decision decision = valid.getDecision();
        decision.getAction().setSpeechEvidenceIds(Collections.singletonList(valid.getEvidence().getSpeechEvidence().get(0).getId()));
        HighlightClipReview missing = new HighlightClipReview(valid.getSource(), decision, valid.getEvidence(), valid.getInputIndex(), "context-001");
        assertFalse(missing.isAccepted()); assertEquals("missing_comic_reference", missing.getValidationIssue());
    }

    private HighlightClipReview dialogue() throws Exception {
        Event gap = RemoteHighlightRules.event("kill", "self", "gap target", 20, 19); gap.setDeltaKills(2);
        HighlightEvidence evidence = new HighlightEvidence(Collections.singletonList(gap), Collections.singletonList(new BlockedInterval(0, 40)));
        ChatLine reaction = new ChatLine(); reaction.setSecond(18); reaction.setText("REMOVED_CHAT");
        evidence.attachMedia(40, "fixture", Arrays.asList(
                AsrSegment.builder().startTime(2).endTime(5).text("按说明这个零件肯定能装进去").build(),
                AsrSegment.builder().startTime(18).endTime(21).text("REMOVED_WAIT").build(),
                AsrSegment.builder().startTime(28).endTime(31).text("说明书是不是拿反了").build(),
                AsrSegment.builder().startTime(30).endTime(31).text("还真是").build()), Collections.singletonList(reaction));
        HighlightClipReview template = result(evidence, Kind.COMIC_MOMENT, "unknown", 0, 39);
        Decision d = template.getDecision(); d.setActor("unknown"); d.getAction().setType(ActionType.DIALOGUE_PAYOFF);
        d.getAction().setSpeechEvidenceIds(Arrays.asList(evidence.getSpeechEvidence().get(0).getId(),
                evidence.getSpeechEvidence().get(2).getId(), evidence.getSpeechEvidence().get(3).getId()));
        ComicBasis basis = new ComicBasis(); basis.setRelation(ComicRelation.DIALOGUE_EXCHANGE);
        basis.setSetupId(evidence.getSpeechEvidence().get(2).getId()); basis.setPayoffId(evidence.getSpeechEvidence().get(3).getId());
        d.getAction().setComicBasis(basis); d.setStartEvidenceId("background"); d.setCoreEvidenceId("background"); d.setEndEvidenceId("background");
        d.setEvidenceIds(Collections.singletonList("background")); d.getAction().setEvidenceIds(d.getEvidenceIds());
        LifeCheck check = new LifeCheck(); check.setEvidenceId("background"); check.setState("unknown"); d.setLifeStates(Collections.singletonList(check));
        Map<String, ImageEvidence> images = Collections.singletonMap("background", new ImageEvidence(3, "image", "digest"));
        return new HighlightClipReview(template.getSource(), d, evidence, images, "context-001");
    }

    @Test public void tooFewValidProcessImagesAreRejectedWithoutTurningEvidenceAbsenceIntoDependencyFailure() throws Exception {
        HighlightClipReview template = result(evidence(3, 0, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 11);
        Decision decision = template.getDecision(); decision.getAction().setEvidenceIds(Arrays.asList("core", "end"));
        HighlightClipReview rejected = new HighlightClipReview(template.getSource(), decision, template.getEvidence(),
                template.getInputIndex(), "action-001");
        assertFalse(rejected.isAccepted()); assertEquals("incomplete_action_sequence", rejected.getValidationIssue());
        assertTrue(rejected.getDecision().isHighlight());
        decision.getAction().setEvidenceIds(Arrays.asList("start", "core", "end"));
        decision.setEvidenceIds(Collections.singletonList("core"));
        assertEquals("incomplete_action_sequence", new HighlightClipReview(template.getSource(), decision,
                template.getEvidence(), template.getInputIndex(), "action-001").getValidationIssue());
        decision.getAction().setEvidenceIds(Arrays.asList("core", "unknown", "end"));
        try {
            new HighlightClipReview(template.getSource(), decision, template.getEvidence(), template.getInputIndex(), "action-001");
            fail("Unknown references cannot become normal no-highlight decisions");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("unknown evidence image")); }
    }
    @Test public void suppliedEarlierFramePreservesTheFirstResultWithoutChangingTheModelDecision() throws Exception {
        HighlightEvidence first = evidence(1, 0, Collections.emptyList());
        Event later = RemoteHighlightRules.event("kill", "self", "later target", 10, 9); later.setDeltaKills(2);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(first.getEvents().get(0), later), Collections.emptyList());
        evidence.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview proposed = result(evidence, Kind.MULTI_KILL, "unknown", 7, 11);
        Decision raw = proposed.getDecision(); raw.setCoreEvidenceId("later-core");
        Map<String, ImageEvidence> images = new LinkedHashMap<>(proposed.getInputIndex());
        images.put("observed-before", new ImageEvidence(4, "image", "digest"));
        images.put("later-core", new ImageEvidence(9, "image", "digest"));
        raw.setEvidenceIds(Arrays.asList("start", "later-core", "end")); raw.getAction().setEvidenceIds(raw.getEvidenceIds());
        LifeCheck core = new LifeCheck(); core.setEvidenceId("later-core"); core.setState("unknown");
        raw.setLifeStates(Arrays.asList(core, raw.getLifeStates().get(1)));
        HighlightClipReview complete = new HighlightClipReview(proposed.getSource(), raw, evidence, images, "action-001");
        assertTrue(complete.isAccepted()); assertEquals(4, complete.getStart(), 0);
        assertEquals("observed-before", complete.getOutputStartEvidenceId());
        assertEquals("start", complete.getDecision().getStartEvidenceId()); assertEquals("start", raw.getStartEvidenceId());
        assertEquals(4, complete.keyImages().get(0).getPts(), 0);
    }

    @Test public void suppliedOutcomeFrameIncludesDeathWithoutInventingAModelLifeCheck() throws Exception {
        HighlightEvidence evidence = evidence(3, 1, Collections.emptyList());
        HighlightClipReview proposed = result(evidence, Kind.MULTI_KILL, "unknown", 0, 8);
        Map<String, ImageEvidence> images = new LinkedHashMap<>(proposed.getInputIndex());
        images.put("observed-outcome", new ImageEvidence(11, "image", "digest"));
        HighlightClipReview complete = new HighlightClipReview(proposed.getSource(), proposed.getDecision(), evidence, images, "action-001");
        assertTrue(complete.isAccepted()); assertEquals(12, complete.getEnd(), 0);
        assertEquals("observed-outcome", complete.getOutputEndEvidenceId());
        assertEquals("end", complete.getDecision().getEndEvidenceId());
        assertEquals(2, complete.getDecision().getLifeStates().size());
    }

    @Test public void visualComedyDoesNotRequireAFabricatedKillOrKillKeyword() throws Exception {
        HighlightClipReview review = comic(ActionType.VISUAL_REVERSAL, Collections.emptyList(), Collections.emptyList());
        assertTrue(review.isAccepted()); assertEquals("", review.headlineKeyword());
        assertEquals(0, review.outputEvidence().getObservedSelfKills());
    }

    @Test public void dialogueReactionAfterDefeatMayCompleteAnIncludedOwnSetup() throws Exception {
        AsrSegment speech = AsrSegment.builder()
                .startTime(7).endTime(10).text("刚说完就翻车了").build();
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(),
                Collections.singletonList(new BlockedInterval(6, 20)));
        evidence.attachMedia(40, "fixture", Collections.singletonList(speech), Collections.emptyList());
        HighlightClipReview template = comic(ActionType.DIALOGUE_PAYOFF, Collections.singletonList(speech),
                Collections.singletonList(evidence.getSpeechEvidence().get(0).getId()));
        Map<String, ImageEvidence> images = new LinkedHashMap<>(template.getInputIndex());
        images.put("core", new ImageEvidence(8, "image", "digest"));
        HighlightClipReview result = new HighlightClipReview(template.getSource(), template.getDecision(), evidence, images, "context-001");
        assertTrue(result.isAccepted());
        assertEquals(0, result.outputEvidence().getObservedSelfKills());
        images.put("start", new ImageEvidence(7, "image", "digest"));
        assertEquals("blocked_view", new HighlightClipReview(template.getSource(), template.getDecision(), evidence,
                images, "context-001").getValidationIssue());
    }

    @Test public void combatOutputStillRejectsASpectatedAftermath() throws Exception {
        HighlightEvidence observed = evidence(2, 0, Collections.emptyList());
        HighlightEvidence blocked = new HighlightEvidence(observed.getEvents(), Collections.singletonList(new BlockedInterval(7, 20)));
        blocked.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        assertEquals("blocked_view", result(blocked, Kind.MULTI_KILL, "unknown", 0, 11).getValidationIssue());
    }

    @Test public void dialoguePayoffRequiresProvidedSpeechWhoseSetupIsKeptInTheOutput() throws Exception {
        AsrSegment speech = AsrSegment.builder()
                .startTime(2).endTime(5).text("这块应该刚好能装进去").build();
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(40, "fixture", Collections.singletonList(speech), Collections.emptyList());
        String id = evidence.getSpeechEvidence().get(0).getId();
        HighlightClipReview valid = comic(ActionType.DIALOGUE_PAYOFF, Collections.singletonList(speech), Collections.singletonList(id));
        assertTrue(valid.isAccepted());
        assertEquals(id, evidence.forRange(1, 12).getSpeechEvidence().get(0).getId());
        assertEquals("missing_dialogue_evidence", comic(ActionType.DIALOGUE_PAYOFF,
                Collections.singletonList(speech), Collections.singletonList("not-provided")).getValidationIssue());
        speech.setEndTime(16);
        evidence.attachMedia(40, "fixture", Collections.singletonList(speech), Collections.emptyList());
        HighlightClipReview completed = comic(ActionType.DIALOGUE_PAYOFF, Collections.singletonList(speech),
                Collections.singletonList(evidence.getSpeechEvidence().get(0).getId()));
        assertTrue(completed.isAccepted()); assertEquals(17, completed.getEnd(), 0);
        assertEquals("end", completed.getDecision().getEndEvidenceId());
        speech.setEndTime(46);
        evidence.attachMedia(40, "fixture", Collections.singletonList(speech), Collections.emptyList());
        assertEquals("missing_dialogue_evidence", comic(ActionType.DIALOGUE_PAYOFF,
                Collections.singletonList(speech), Collections.singletonList(evidence.getSpeechEvidence().get(0).getId())).getValidationIssue());
    }

    @Test public void earlierSpeechCannotMakeAnAlreadySpectatedVisualSetupBecomeOwned() throws Exception {
        AsrSegment speech = AsrSegment.builder()
                .startTime(2).endTime(10).text("怎么会变成这样").build();
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.singletonList(new BlockedInterval(6, 20)));
        evidence.attachMedia(40, "fixture", Collections.singletonList(speech), Collections.emptyList());
        HighlightClipReview template = comic(ActionType.DIALOGUE_PAYOFF, Collections.singletonList(speech),
                Collections.singletonList(evidence.getSpeechEvidence().get(0).getId()));
        Map<String, ImageEvidence> images = new LinkedHashMap<>(template.getInputIndex());
        images.put("start", new ImageEvidence(7, "image", "digest")); images.put("core", new ImageEvidence(8, "image", "digest"));
        HighlightClipReview result = new HighlightClipReview(template.getSource(), template.getDecision(), evidence, images, "context-001");
        assertEquals(2, result.getStart(), 0); assertEquals("blocked_view", result.getValidationIssue());
    }

    @Test public void comicMomentCannotBorrowOtherMomentsKillsOrUseACombatActionType() throws Exception {
        HighlightClipReview comic = comic(ActionType.VISUAL_REVERSAL, Collections.emptyList(), Collections.emptyList());
        HighlightEvidence outside = evidence(3, 0, Collections.emptyList());
        Event event = outside.getEvents().get(0); event.setFirstSeen(30); event.setLastSeen(30);
        HighlightClipReview scoped = new HighlightClipReview(comic.getSource(), comic.getDecision(), outside,
                comic.getInputIndex(), "context-001");
        assertTrue(scoped.isAccepted()); assertEquals(0, scoped.outputEvidence().getObservedSelfKills());
        assertEquals("inconsistent_content_kind", comic(ActionType.POSITIONING,
                Collections.emptyList(), Collections.emptyList()).getValidationIssue());
    }

    private HighlightClipReview comic(ActionType type, List<AsrSegment> speech, List<String> ids) throws Exception {
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(40, "fixture", speech, Collections.emptyList());
        HighlightClipReview initial = result(evidence, Kind.COMIC_MOMENT, "unknown", 0, 11);
        Decision decision = initial.getDecision(); decision.getAction().setType(type); decision.getAction().setSpeechEvidenceIds(ids);
        ComicBasis basis = new ComicBasis(); basis.setSetupId("start");
        basis.setRelation(type == ActionType.DIALOGUE_PAYOFF ? ComicRelation.EVENT_THEN_REACTION : ComicRelation.VISUAL_INCONGRUITY);
        basis.setPayoffId(type == ActionType.DIALOGUE_PAYOFF && !ids.isEmpty() ? ids.get(0) : "end");
        decision.getAction().setComicBasis(basis);
        return new HighlightClipReview(initial.getSource(), decision, evidence, initial.getInputIndex(), "context-001");
    }

    @Test public void retrospectiveSpeechCannotBecomeAnEarlierPromiseButCanRemainAnOrderedReaction() throws Exception {
        AsrSegment speech = AsrSegment.builder()
                .startTime(20).endTime(24).text("我以为能装好，是我看反了").build();
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(40, "fixture", Collections.singletonList(speech), Collections.emptyList());
        String id = evidence.getSpeechEvidence().get(0).getId();
        HighlightClipReview reaction = comic(ActionType.DIALOGUE_PAYOFF, Collections.singletonList(speech), Collections.singletonList(id));
        assertTrue(reaction.isAccepted()); assertEquals(25, reaction.getEnd(), 0);
        Decision inverted = reaction.getDecision();
        inverted.getAction().getComicBasis().setRelation(ComicRelation.SPEECH_THEN_EVENT);
        inverted.getAction().getComicBasis().setSetupId(id); inverted.getAction().getComicBasis().setPayoffId("core");
        HighlightClipReview invalid = new HighlightClipReview(reaction.getSource(), inverted, evidence, reaction.getInputIndex(), "context-001");
        assertEquals("reversed_or_omitted_comic_cause", invalid.getValidationIssue());
        assertEquals("我以为能装好，是我看反了", invalid.getEvidence().getSpeechEvidence().get(0).getText());
        Decision missing = reaction.getDecision(); missing.getAction().getComicBasis().setPayoffId("not-provided");
        assertEquals("missing_comic_reference", new HighlightClipReview(reaction.getSource(), missing, evidence,
                reaction.getInputIndex(), "context-001").getValidationIssue());
        missing.getAction().setComicBasis(null);
        assertEquals("missing_comic_basis", new HighlightClipReview(reaction.getSource(), missing, evidence,
                reaction.getInputIndex(), "context-001").getValidationIssue());
        assertTrue(reaction.isAccepted());
    }

    @Test public void lowHealthWithUnknownEndingCannotClaimSurvival() throws Exception {
        HighlightClipReview review = result(evidence(1, 0, Collections.singletonList(
                new LifeObservation(6, 100, 1000, null, LifeState.ALIVE))), Kind.LOW_HEALTH_OUTPLAY, "unknown", 0, 11);
        assertFalse(review.isAccepted());
        assertEquals("unverified_low_health_survival", review.getValidationIssue());
    }

    @Test public void accumulatedKillsWithoutComboEvidenceAreNotNamedAsAnInGameTripleKill() throws Exception {
        List<Event> events = new ArrayList<>();
        for (int time : new int[]{5, 32, 59}) {
            Event event = RemoteHighlightRules.event("kill", "self", "target-" + time, time, time - 1);
            event.setDeltaKills(1); events.add(event);
        }
        HighlightEvidence evidence = new HighlightEvidence(events, Collections.emptyList());
        evidence.attachMedia(90, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview review = result(evidence, Kind.MULTI_KILL, "unknown", 0, 64);
        assertTrue(review.isAccepted());
        assertEquals("3次击杀", review.headlineKeyword());
    }

    @Test public void overlappingContextFromDifferentCandidateFilesIsDeduplicatedOnSourceTimeline() throws Exception {
        HighlightEvidence left = evidence(3, 0, Collections.emptyList()).withTimeline(new TimelineOrigin("recording", 100));
        HighlightEvidence right = evidence(3, 0, Collections.emptyList()).withTimeline(new TimelineOrigin("recording", 105));
        HighlightClipReview first = result(left, Kind.MULTI_KILL, "unknown", 0, 11);
        HighlightClipReview second = result(right, Kind.MULTI_KILL, "unknown", 0, 11);
        second = new HighlightClipReview(new File("another-candidate.mp4"), second.getDecision(), right, second.getInputIndex(), "action-001");
        assertTrue(first.overlaps(second));
    }

    @Test public void comboNoticeRequiresANearbyOwnKillAndDoesNotUseChatHistory() throws Exception {
        HighlightEvidence source = evidence(3, 0, Collections.emptyList());
        List<Event> events = new ArrayList<>(source.getEvents());
        Event notice = RemoteHighlightRules.event("combo_notice", "unknown", "triple", 6, 5);
        notice.setEligible(false); notice.setComboSize(3); events.add(notice);
        HighlightEvidence observed = new HighlightEvidence(events, Collections.emptyList());
        observed.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview confirmed = result(observed, Kind.MULTI_KILL, "unknown", 0, 11);
        // 已引用的本人连杀画面与战果、横幅同帧时，不依赖模型重复标注可选的横幅编号。
        assertEquals("三杀", confirmed.headlineKeyword());
        notice.setFirstSeen(7); notice.setLastSeen(7);
        assertEquals("3次击杀", result(observed, Kind.MULTI_KILL, "unknown", 0, 11).headlineKeyword());
        notice.setFirstSeen(6); notice.setLastSeen(6);
        Decision d = confirmed.getDecision(); d.setComboEvidenceId("core");
        confirmed = new HighlightClipReview(confirmed.getSource(), d, observed, confirmed.getInputIndex(), "action-001");
        assertEquals("三杀", confirmed.headlineKeyword());
        notice.setLastSeen(8);
        assertEquals(3, observed.confirmedCombo(7.5, 8.5));
        assertEquals(0, observed.confirmedCombo(8.5, 9.5));
        notice.setFirstSeen(25); notice.setLastSeen(25);
        assertEquals("3次击杀", result(observed, Kind.MULTI_KILL, "unknown", 0, 26).headlineKeyword());
    }

    @Test public void headlineUsesConfirmedResultsInsteadOfHallucinatedModelNarrative() throws Exception {
        HighlightClipReview triple = result(evidence(3, 1, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 11);
        Decision narrative = triple.getDecision(); narrative.setReason("船长无伤五杀并极限生还");
        triple = new HighlightClipReview(triple.getSource(), narrative, triple.getEvidence(), triple.getInputIndex(), "action-001");
        assertEquals("3次击杀", triple.headlineKeyword());
        assertFalse(HighlightClipReview.allowsComboText(narrative.getReason(), triple.headlineKeyword()));
    }

    @Test public void noDeathIncrementDoesNotAllowHeadlineToClaimSurvival() throws Exception {
        HighlightClipReview unknown = result(evidence(1, 0, Collections.emptyList()), Kind.MECHANICAL_OUTPLAY, "unknown", 0, 11);
        assertEquals("击杀", unknown.headlineKeyword());
        assertEquals("unknown", unknown.outputEvidence().lifeStateAt(unknown.getEnd()));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectedActionCannotBecomeAHeadline() throws Exception {
        HighlightClipReview rejected = result(evidence(1, 1, Collections.emptyList()), Kind.MECHANICAL_OUTPLAY, "unknown", 0, 11);
        new HighlightHeadlineWriter().write(
                new HighlightContentContext(HighlightGame.LOL, "test"), Collections.singletonList(rejected), new File("."));
    }

    @Test public void visibleDeathCountdownOverridesResidualPositiveHealthAndModelAliveClaim() throws Exception {
        HighlightEvidence evidence = evidence(1, 1, Arrays.asList(
                new LifeObservation(6, 4, 1120, 14, LifeState.DEAD), new LifeObservation(11, 6, 1120, 9, LifeState.DEAD)));
        HighlightClipReview review = result(evidence, Kind.MECHANICAL_OUTPLAY, "alive", 0, 11);
        assertFalse(review.isAccepted()); assertEquals("life_state_conflict", review.getValidationIssue());
        assertNull(evidence.minimumHealth(0, 12));
    }

    @Test public void ordinaryExchangeCannotBecomeMechanicalHighlightByScoreAlone() throws Exception {
        HighlightClipReview review = result(evidence(1, 1, Collections.emptyList()), Kind.MECHANICAL_OUTPLAY, "unknown", 0, 11);
        assertFalse(review.isAccepted()); assertEquals("unfavorable_exchange", review.getValidationIssue());
    }

    @Test public void multipleKillsCanRemainEvenWhenTheCompleteResultIncludesDeath() throws Exception {
        HighlightClipReview review = result(evidence(3, 1, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 11);
        assertTrue(review.isAccepted()); assertEquals(12, review.getEnd(), 0);
        assertEquals(3, review.outputEvidence().getObservedSelfKills()); assertEquals(1, review.outputEvidence().getObservedSelfDeaths());
    }

    @Test public void trimmingCannotHideANearbyDeathOrEarlierKillFromTheSameGroup() throws Exception {
        HighlightClipReview deathOmitted = result(evidence(3, 1, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 8);
        assertFalse(deathOmitted.isAccepted()); assertEquals("omitted_death_outcome", deathOmitted.getValidationIssue());
        HighlightEvidence two = evidence(1, 0, Collections.emptyList());
        Event second = RemoteHighlightRules.event("kill", "self", "target-2", 10, 9); second.setDeltaKills(1);
        two = new HighlightEvidence(Arrays.asList(two.getEvents().get(0), second), Collections.emptyList());
        two.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        assertEquals("omitted_group_result", result(two, Kind.MULTI_KILL, "unknown", 7, 11).getValidationIssue());
    }

    @Test public void lowHealthNeedsRealAliveHudEvidenceNearTheAction() throws Exception {
        assertFalse(result(evidence(1, 0, Collections.singletonList(new LifeObservation(6, 500, 1000, null, LifeState.ALIVE))),
                Kind.LOW_HEALTH_OUTPLAY, "alive", 0, 11).isAccepted());
        assertTrue(result(evidence(1, 0, Arrays.asList(new LifeObservation(6, 100, 1000, null, LifeState.ALIVE),
                new LifeObservation(12, 100, 1000, null, LifeState.ALIVE))),
                Kind.LOW_HEALTH_OUTPLAY, "alive", 0, 11).isAccepted());
    }

    @Test public void unknownModelStateCannotOverrideVisibleDeathWhenKdaWasUnreadable() throws Exception {
        HighlightEvidence observed = evidence(1, 0, Arrays.asList(
                new LifeObservation(6, 100, 1000, null, LifeState.ALIVE),
                new LifeObservation(11, 4, 1000, 14, LifeState.DEAD)));
        HighlightClipReview review = result(observed, Kind.LOW_HEALTH_OUTPLAY, "unknown", 0, 11);
        assertFalse(review.isAccepted());
        assertEquals("unverified_low_health_survival", review.getValidationIssue());
    }

    @Test public void outputQuotaAndOverlapApplyAfterRankingAndCannotMutateTheReview() throws Exception {
        HighlightClipReview first = result(evidence(3, 0, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 11);
        HighlightClipReview overlap = result(evidence(3, 0, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 1, 11);
        first.getDecision().setOutcome("not_highlight"); first.getDecision().setScore(0d);
        assertTrue(first.isAccepted()); assertEquals(8, first.getDecision().getScore(), 0);
        HighlightReviewPolicy policy = HighlightReviewPolicy.forGame(HighlightGame.LOL);
        assertTrue(first.fits(policy));
        assertTrue(first.overlaps(overlap));
    }

    @Test public void visualEditRemovesWaitingWithoutChangingSourceFactsAndOwnsItsIntervals() throws Exception {
        HighlightClipReview original = result(evidence(2, 0, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 30);
        VideoInterval first = new VideoInterval(original.getSource(), 0, 7);
        List<VideoInterval> proposed = new ArrayList<>(Arrays.asList(first,
                new VideoInterval(original.getSource(), 28, 31)));
        HighlightClipReview edited = original.withOutputIntervals(proposed);
        first.setSecondToVideoEnd(1); proposed.clear();
        assertEquals(10, edited.getOutputDuration(), 0);
        assertEquals(7, edited.getOutputIntervals().get(0).getSecondToVideoEnd(), 0);
        assertEquals(2, edited.outputEvidence().getObservedSelfKills());
        assertEquals(31, original.getOutputDuration(), 0);
        edited.getOutputIntervals().get(0).setSecondToVideoEnd(1);
        assertEquals(10, edited.getOutputDuration(), 0);
    }

    @Test public void visualEditCannotKeepOnlyAResultAfterRemovingItsObservedProcess() throws Exception {
        HighlightClipReview original = result(evidence(2, 0, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 30);
        try {
            original.withOutputIntervals(Arrays.asList(
                    new VideoInterval(original.getSource(), 0, 1),
                    new VideoInterval(original.getSource(), 6, 7),
                    new VideoInterval(original.getSource(), 28, 31)));
            fail("Result-only edit accepted");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("complete source evidence")); }
    }

    @Test public void visualEditMustKeepUnknownActorObservationsWithoutClaimingTheirResults() throws Exception {
        Event event = RemoteHighlightRules.event("knockdown", "unknown", "target", 16, 15); event.setEligible(true);
        HighlightEvidence observed = new HighlightEvidence(Collections.singletonList(event), Collections.emptyList());
        observed.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview base = comic(ActionType.VISUAL_REVERSAL, Collections.emptyList(), Collections.emptyList());
        Map<String, ImageEvidence> images = new LinkedHashMap<>(base.getInputIndex());
        images.put("end", new ImageEvidence(20, "image", "digest"));
        HighlightClipReview original = new HighlightClipReview(base.getSource(), base.getDecision(), observed, images, "context-001");
        assertTrue(original.isAccepted());
        try {
            original.withOutputIntervals(Arrays.asList(new VideoInterval(original.getSource(), 0, 12),
                    new VideoInterval(original.getSource(), 16, 21)));
            fail("Unknown-actor observed process removed");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("complete source evidence")); }
        assertEquals(0, original.outputEvidence().getObservedSelfKills());
    }

    @Test public void visualEditRejectsDifferentSourcesAndReverseChronology() throws Exception {
        HighlightClipReview original = result(evidence(2, 0, Collections.emptyList()), Kind.MULTI_KILL, "unknown", 0, 30);
        for (List<VideoInterval> intervals : Arrays.asList(
                Collections.singletonList(new VideoInterval(new File("other.mp4"), 0, 31)),
                Arrays.asList(new VideoInterval(original.getSource(), 28, 31),
                        new VideoInterval(original.getSource(), 0, 7)))) {
            try { original.withOutputIntervals(intervals); fail("Invalid plan accepted"); }
            catch (IOException expected) { assertTrue(expected.getMessage().startsWith("Visual edit plan")); }
        }
    }

    @Test public void visualEditCannotExpandACombatSceneIntoExcludedPerspective() throws Exception {
        HighlightEvidence observed = evidence(2, 0, Collections.emptyList());
        HighlightEvidence scoped = new HighlightEvidence(observed.getEvents(), Collections.singletonList(new BlockedInterval(0, 3)));
        scoped.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview original = result(scoped, Kind.MULTI_KILL, "unknown", 4, 11);
        assertTrue(original.isAccepted());
        try {
            original.withOutputIntervals(Collections.singletonList(
                    new VideoInterval(original.getSource(), 2, 12)));
            fail("Excluded perspective restored");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("excluded perspective")); }
    }

    @Test public void visualEditMustKeepEachCitedSentenceCompleteAcrossJumpCuts() throws Exception {
        AsrSegment speech = AsrSegment.builder()
                .startTime(20).endTime(24).text("不是少了零件，是我还没有装完").build();
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(40, "fixture", Collections.singletonList(speech), Collections.emptyList());
        HighlightClipReview original = comic(ActionType.DIALOGUE_PAYOFF, Collections.singletonList(speech),
                Collections.singletonList(evidence.getSpeechEvidence().get(0).getId()));
        assertTrue(original.isAccepted());
        try {
            original.withOutputIntervals(Arrays.asList(new VideoInterval(original.getSource(), 0, 12),
                    new VideoInterval(original.getSource(), 22, 25)));
            fail("Sentence negation removed");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("complete source evidence")); }
    }

    @Test public void visualEditCannotRemoveASubsequentFightWithDamageButNoKill() throws Exception {
        HighlightEvidence observed = evidence(2, 0, Arrays.asList(
                new LifeObservation(26, 55, 100, null, LifeState.UNKNOWN),
                new LifeObservation(25, 100, 100, null, LifeState.UNKNOWN)));
        HighlightClipReview original = result(observed, Kind.MULTI_KILL, "unknown", 0, 30);
        try {
            original.withOutputIntervals(Arrays.asList(new VideoInterval(original.getSource(), 0, 7),
                    new VideoInterval(original.getSource(), 28, 31)));
            fail("Unproductive but real fight was removed");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("complete source evidence")); }
        HighlightClipReview complete = original.withOutputIntervals(Arrays.asList(
                new VideoInterval(original.getSource(), 0, 7),
                new VideoInterval(original.getSource(), 20, 31)));
        assertEquals(18, complete.getOutputDuration(), 0);
    }

    @Test public void newProposalCompletesAnIntersectingDamageWindowButRestorationStaysStrict() throws Exception {
        HighlightClipReview original = result(evidence(2, 0, Arrays.asList(
                new LifeObservation(25, 100, 100, null, LifeState.UNKNOWN),
                new LifeObservation(26, 55, 100, null, LifeState.UNKNOWN))), Kind.MULTI_KILL, "unknown", 0, 30);
        List<VideoInterval> proposal = Arrays.asList(
                new VideoInterval(original.getSource(), 0, 7),
                new VideoInterval(original.getSource(), 20.25, 31));
        try { original.withOutputIntervals(proposal); fail("Incomplete persisted plan accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("from: 20.0")); }
        HighlightClipReview completed = HighlightEditPlan.complete(original, proposal);
        assertEquals(20, completed.getOutputIntervals().get(1).getSecondFromVideoStart(), 0);
        assertEquals(18, completed.getOutputDuration(), 0);
    }

    @Test public void boundaryCompletionDoesNotReselectAnEntirelyOmittedFight() throws Exception {
        HighlightClipReview original = result(evidence(2, 0, Arrays.asList(
                new LifeObservation(25, 100, 100, null, LifeState.UNKNOWN),
                new LifeObservation(26, 55, 100, null, LifeState.UNKNOWN))), Kind.MULTI_KILL, "unknown", 0, 30);
        try {
            HighlightEditPlan.complete(original, Arrays.asList(
                    new VideoInterval(original.getSource(), 0, 7),
                    new VideoInterval(original.getSource(), 28, 31)));
            fail("Entirely omitted fight silently reselected");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("complete source evidence")); }
    }

    private HighlightEvidence evidence(int kills, int deaths, List<LifeObservation> life) {
        List<Event> events = new ArrayList<>();
        Event kill = RemoteHighlightRules.event("kill", "self", "target", 6, 5); kill.setDeltaKills(kills); kill.setDeltaDeaths(0);
        events.add(kill);
        if (deaths > 0) {
            Event death = RemoteHighlightRules.event("death", "self", "self", 10, 9);
            death.setEligible(false); death.setDeltaDeaths(deaths); events.add(death);
        }
        HighlightEvidence evidence = new HighlightEvidence(events, Collections.emptyList(), life);
        evidence.attachMedia(40, "fixture", Collections.emptyList(), Collections.emptyList()); return evidence;
    }

    private HighlightClipReview result(HighlightEvidence evidence, Kind kind, String state, double from, double to) throws Exception {
        Decision d = new Decision(); d.setOutcome("highlight"); d.setScore(8d); d.setActor("self");
        d.setKind(kind); d.setReason("visible operation"); d.setStartEvidenceId("start"); d.setCoreEvidenceId("core"); d.setEndEvidenceId("end");
        double core = Math.max(6, from);
        Map<String, ImageEvidence> index = new LinkedHashMap<>();
        index.put("start", new ImageEvidence(from, "image", "digest")); index.put("core", new ImageEvidence(core, "image", "digest"));
        index.put("end", new ImageEvidence(to, "image", "digest")); d.setEvidenceIds(Arrays.asList("start", "core", "end"));
        LifeCheck a = new LifeCheck(); a.setEvidenceId("core"); a.setState(state);
        LifeCheck b = new LifeCheck(); b.setEvidenceId("end"); b.setState(state); d.setLifeStates(Arrays.asList(a, b));
        Action action = new Action(); action.setType(kind == Kind.MULTI_KILL ? ActionType.CHAIN_KILLS : ActionType.POSITIONING);
        action.setDescription("Visible fixture action"); action.setEvidenceIds(d.getEvidenceIds()); d.setAction(action);
        return new HighlightClipReview(new File("fixture.mp4"), d, evidence, index, "action-001");
    }
}
