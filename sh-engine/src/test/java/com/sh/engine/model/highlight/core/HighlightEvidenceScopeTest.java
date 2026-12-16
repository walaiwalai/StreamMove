package com.sh.engine.model.highlight.core;

import com.alibaba.fastjson.JSON;
import com.sh.engine.model.asr.AsrSegment;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class HighlightEvidenceScopeTest {
    @Test public void reactionSummaryIsBoundedScopedAndPreservesRawMessagesAndTimeRange() {
        List<ChatLine> raw = Arrays.asList(chat(12, "reaction"), chat(11, "reaction"), chat(25, "reaction"),
                chat(10, "other"), chat(13, "reaction"));
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(30, "fixture", Collections.emptyList(), raw);
        List<ChatReaction> summary = evidence.forRange(10, 15).chatReactions(1);
        assertEquals(1, summary.size()); assertEquals("reaction", summary.get(0).getText());
        assertEquals(3, summary.get(0).getCount()); assertEquals(11, summary.get(0).getFirstSecond(), 0);
        assertEquals(13, summary.get(0).getLastSecond(), 0); assertEquals(5, evidence.getChat().size());
        try { summary.clear(); fail("Reaction summary escaped mutable"); }
        catch (UnsupportedOperationException expected) { assertEquals(1, summary.size()); }
    }

    @Test public void aDeathTransitionDoesNotMakeTheNearestSecondAnExactSubsecondFact() {
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList(), Arrays.asList(
                new LifeObservation(4, 100, 1000, null, LifeState.ALIVE),
                new LifeObservation(5, 4, 1000, 14, LifeState.DEAD),
                new LifeObservation(6, 5, 1000, 13, LifeState.DEAD)));
        evidence.attachMedia(10, "fixture", Collections.emptyList(), Collections.emptyList());
        assertEquals("unknown", evidence.lifeStateAt(4.3));
        assertEquals("dead", evidence.lifeStateAt(5.3));
        HighlightEvidence refined = evidence.withLifeObservations(Arrays.asList(
                evidence.getLifeObservations().get(0), new LifeObservation(4.3, 0, 1000, null, LifeState.DEAD)));
        assertEquals("dead", refined.lifeStateAt(4.3));
        assertEquals("unknown", evidence.lifeStateAt(4.3));
        assertEquals(evidence.getContextEnd(), refined.getContextEnd(), 0);
    }

    @Test public void laterIndependentDeathSpeechAndChatCannotChangeEarlierAction() {
        Event kill = event(38, true);
        kill.setDeltaKills(1);
        Event death = event(73, false);
        death.setDeltaDeaths(1);
        Event later = event(90, true);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(kill, death, later),
                Collections.singletonList(new BlockedInterval(72, 80)));
        evidence.attachMedia(150, "candidate.mp4", Arrays.asList(speech(25, "first action"), speech(74, "later mistake")),
                Arrays.asList(chat(32, "first reaction"), chat(75, "later reaction")));
        List<List<Event>> groups = evidence.actionGroups(28);
        assertEquals(2, groups.size());
        HighlightEvidence scoped = evidence.forAction(groups.get(0), 20, 8);
        assertEquals(18, scoped.getContextStart(), 0);
        assertEquals(46, scoped.getContextEnd(), 0);
        assertEquals(150, scoped.getDuration(), 0);
        assertEquals(1, scoped.getObservedSelfKills());
        assertEquals(0, scoped.getObservedSelfDeaths());
        assertEquals(1, evidence.getObservedSelfDeaths());
        assertEquals(Collections.singletonList(kill), scoped.getEvents());
        assertEquals("first action", scoped.getAsr().get(0).getText());
        assertEquals(1, scoped.getAsr().size());
        assertEquals("first reaction", scoped.getChat().get(0).getText());
        assertTrue(scoped.getBlockedIntervals().isEmpty());
        assertEquals(3, evidence.getEvents().size());
        assertFalse(JSON.toJSONString(kill).contains("eligibleSelf"));
        try { groups.get(0).add(death); fail("Action group escaped mutable"); }
        catch (UnsupportedOperationException expected) { assertEquals(1, groups.get(0).size()); }
    }

    @Test public void deathAndNegativeSpeechInsideTheSameActionRemainVisible() {
        Event death = event(33, false);
        death.setDeltaDeaths(1);
        Event kill = event(38, true);
        kill.setDeltaKills(1);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(death, kill), Collections.emptyList());
        evidence.attachMedia(120, "candidate.mp4", Collections.singletonList(speech(37, "trade outcome")),
                Collections.singletonList(chat(39, "trade reaction")));
        List<List<Event>> groups = evidence.actionGroups(28);
        assertEquals(1, groups.size());
        HighlightEvidence scoped = evidence.forAction(groups.get(0), 20, 8);
        assertEquals(2, scoped.getEvents().size());
        assertEquals(1, scoped.getObservedSelfDeaths());
        assertEquals(1, scoped.getObservedSelfKills());
        assertEquals("trade outcome", scoped.getAsr().get(0).getText());
        assertEquals("trade reaction", scoped.getChat().get(0).getText());
        assertFalse(death.isEligibleSelf());
        assertTrue(kill.isEligibleSelf());
    }

    private Event event(double at, boolean positive) {
        Event event = new Event();
        event.setActor("self");
        event.setKind(positive ? "kill" : "death");
        event.setFirstSeen(at);
        event.setLastSeen(at);
        event.setLastAbsent(at);
        event.setEligible(positive);
        return event;
    }
    private AsrSegment speech(int at, String text) {
        return AsrSegment.builder().startTime(at).endTime(at + 2).text(text).build();
    }
    private ChatLine chat(double at, String text) {
        ChatLine line = new ChatLine();
        line.setSecond(at);
        line.setText(text);
        return line;
    }
}
