package com.sh.task.highlight;

import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightEditPlan;
import com.sh.task.model.HighlightEvidence;
import com.sh.task.model.AsrSegment;
import com.sh.task.model.VideoInterval;
import com.sh.task.model.HighlightClipReview.*;
import com.sh.task.model.HighlightEvidence.*;
import org.junit.Test;
import java.io.File;
import java.util.*;
import static org.junit.Assert.*;

public class HighlightFocusTest {
    private final File image = new File("frame.jpg");

    private HighlightClipReview clip(String name, double score) throws Exception {
        return HighlightHeadlineWriterTest.source(new File(name), image, score);
    }

    /** 保留原话到结算，拒绝逆序或穿越回合的拼接。 */
    @Test public void protectSpeechUntilVerifiedOutcome() throws Exception {
        HighlightClipReview base = clip("dialogue.mp4", 8);
        Event result = GameHighlightRules.event("session_result", "unknown", "撤离失败", 16, 15);
        result.setEliminationReason("载具撞击");
        Event boundary = GameHighlightRules.event("boundary", "unknown", "session", 16, 16);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(result, boundary), Collections.emptyList());
        evidence.attachMedia(60, "fixture", Collections.singletonList(
                AsrSegment.builder().startTime(7).endTime(9).text("这条路很安全").build()), Collections.emptyList());
        String id = evidence.getSpeechEvidence().get(0).getId();
        Decision d = base.getDecision(); d.setKind(Kind.COMIC_MOMENT);
        d.getAction().setType(ActionType.DIALOGUE_PAYOFF);
        d.getAction().setSpeechEvidenceIds(Collections.singletonList(id));
        ComicBasis basis = new ComicBasis(); basis.setRelation(ComicRelation.SPEECH_THEN_EVENT);
        basis.setSetupId(id); basis.setPayoffId("core"); d.getAction().setComicBasis(basis);
        HighlightClipReview review = new HighlightClipReview(base.getSource(), d, evidence, base.getInputIndex(), "a");
        assertTrue(review.getValidationIssue(), review.isAccepted());
        assertEquals(id, review.getFocus().getEvidenceId());
        assertTrue(HighlightEditPlan.requiredIntervals(review).stream().anyMatch(window ->
                window.getSecondFromVideoStart() <= 7 && window.getSecondToVideoEnd() > 16));
        result.setFirstSeen(25); boundary.setFirstSeen(25);
        assertNull(new HighlightClipReview(base.getSource(), d, evidence, base.getInputIndex(), "a").getFocus());
        Map<String, ImageEvidence> images = new LinkedHashMap<>(base.getInputIndex());
        images.put("end", new ImageEvidence(25, image.toString(), "digest"));
        basis.setPayoffId("end");
        assertNotNull(new HighlightClipReview(base.getSource(), d, evidence, images, "a").getFocus());
        result.setFirstSeen(16); basis.setPayoffId("core");
        boundary.setFirstSeen(12);
        assertNull(new HighlightClipReview(base.getSource(), d, evidence, base.getInputIndex(), "a").getFocus());
        basis.setPayoffId("start");
        assertFalse(new HighlightClipReview(base.getSource(), d, evidence, base.getInputIndex(), "a").isAccepted());
    }

    /** 拆除进度与获胜不等于一人完成。只有本人先拆、队友接手且同局有结果，才保留换人看点。 */
    @Test public void requireBothActorsAndSameRoundForHandoff() throws Exception {
        HighlightClipReview base = clip("handoff.mp4", 9);
        Event start = GameHighlightRules.event("defusing", "self", "spike", 8, 7);
        Event next = GameHighlightRules.event("defusing", "teammate", "spike", 11, 10);
        Event end = GameHighlightRules.event("round_result", "round", "spike", 16, 15);
        end.setOutcome(true);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(start, next, end), Collections.emptyList());
        evidence.attachMedia(60, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview clip = new HighlightClipReview(base.getSource(), base.getDecision(), evidence, base.getInputIndex(), "a");
        assertNotNull(clip.getFocus());
        assertTrue(clip.getFocus().getTo() > end.getFirstSeen());
        assertTrue(HighlightEditPlan.requiredIntervals(clip).stream().anyMatch(range ->
                range.getSecondFromVideoStart() <= 8 && range.getSecondToVideoEnd() > 16));
        end.setSegment(1);
        assertNull(new HighlightClipReview(base.getSource(), base.getDecision(), evidence, base.getInputIndex(), "a").getFocus());
        end.setSegment(0); start.setActor("teammate");
        assertNull(new HighlightClipReview(base.getSource(), base.getDecision(), evidence, base.getInputIndex(), "a").getFocus());
    }

    @Test public void rightEdgeFrameIsExcludedButSpeechMayEndOnTheCut() {
        Event kill = GameHighlightRules.event("kill", "self", "target", 10, 9);
        kill.setDeltaKills(1);
        HighlightEvidence evidence = new HighlightEvidence(Collections.singletonList(kill), Collections.emptyList());
        evidence.attachMedia(12, "test", Collections.singletonList(
                AsrSegment.builder().startTime(7).endTime(10).text("看这里").build()), Collections.emptyList());
        HighlightEvidence cut = evidence.forIntervals(Collections.singletonList(
                new VideoInterval(new File("a.mp4"), 0, 10)));
        assertEquals(0, cut.getObservedSelfKills());
        assertEquals(1, cut.getSpeechEvidence().size());
    }
}
