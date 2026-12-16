package com.sh.engine.processor.plugin.highlight;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.asr.AsrSegment;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.model.highlight.core.HighlightClipReview.*;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;
import org.junit.Test;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import static org.junit.Assert.*;

public class DialogueReviewProtocolTest {
    @Test public void shortRequestAliasesResolveOriginalUtterancesEvenWhenDetailScopeChangesTheirNumbers() throws Exception {
        HighlightEvidence evidence = evidence();
        DialogueReviewProtocol overview = protocol(evidence);
        Decision proposed = overview.decodeProposals(reply("line-002", "line-004")).get(0);
        assertEquals(Arrays.asList(evidence.getSpeechEvidence().get(1).getId(), evidence.getSpeechEvidence().get(3).getId()),
                proposed.getAction().getSpeechEvidenceIds());
        DialogueReviewProtocol detail = protocol(evidence.forRange(1, 24));
        Decision confirmed = detail.decodeDetail(reply("line-001", "line-003"));
        assertEquals(proposed.getAction().getSpeechEvidenceIds(), confirmed.getAction().getSpeechEvidenceIds());
        assertEquals("unknown", confirmed.getActor()); assertNull(confirmed.getCoreEvidenceId()); assertNull(confirmed.getLifeStates());
        assertEquals(8, confirmed.getScore(), 0);
        try { overview.getSpeechIndex().clear(); fail("Source index was mutable"); }
        catch (UnsupportedOperationException expected) { }
    }

    @Test public void pureDialogueNeedsRealContextPicturesAfterRefinementButDoesNotInventVisualActionAnchors() throws Exception {
        HighlightEvidence evidence = evidence(); Decision decision = protocol(evidence).decodeDetail(reply("line-002", "line-004"));
        HighlightClipReview proposed = new HighlightClipReview(new File("fixture.mp4"), decision, evidence,
                Collections.emptyMap(), "dialogue-001");
        assertFalse(proposed.isAccepted()); assertEquals("missing_dialogue_visual_context", proposed.getValidationIssue());
        assertEquals(10, proposed.getOutputDuration(), 0);
        Map<String, ImageEvidence> images = Collections.singletonMap("context", new ImageEvidence(3, "image", "digest"));
        HighlightClipReview confirmed = new HighlightClipReview(proposed.getSource(), decision, evidence, images, "dialogue-001");
        assertTrue(confirmed.isAccepted()); assertEquals(2, confirmed.getOutputIntervals().size());
        assertEquals("No component grades must not earn full marks", 8, confirmed.getDecision().getScore(), 0);
        assertNull(confirmed.getDecision().getGrades());
        assertEquals(2, confirmed.outputEvidence().getSpeechEvidence().size());
        assertEquals(0, confirmed.outputEvidence().getObservedSelfKills());
    }

    @Test public void dialogueGradesRequireEvidenceForEveryCoreDimension() throws Exception {
        HighlightEvidence evidence = evidence();
        JSONObject response = reply("line-002", "line-004");
        JSONObject row = response.getJSONArray("reviews").getJSONObject(0);
        row.put("grades", Arrays.asList(2, 3, 2, 0, 1));
        Decision decision = protocol(evidence).decodeDetail(response);
        Map<String, ImageEvidence> images = Collections.singletonMap("context", new ImageEvidence(3, "image", "digest"));
        HighlightClipReview review = new HighlightClipReview(new File("fixture.mp4"), decision, evidence, images, "dialogue-001");
        assertEquals(0, review.getDecision().getScore(), 0);
        row.put("grades", Arrays.asList("2", "3", "2", "2", "0"));
        assertArrayEquals(new int[]{2, 3, 2, 2, 0}, protocol(evidence).decodeDetail(response).getGrades());
        for (Object bad : Arrays.asList("1分", "1.0", "12", true, 1.5, null)) {
            row.put("grades", Arrays.asList(1, 3, 2, 1, bad));
            reject(protocol(evidence), response);
        }
        row.put("grades", Arrays.asList(1, 3, 2, 1));
        reject(protocol(evidence), response);
    }

    @Test public void ordinaryAndInsufficientOutcomesRemainDifferentAndCannotBecomePositiveProposals() throws Exception {
        DialogueReviewProtocol protocol = protocol(evidence());
        for (String outcome : Arrays.asList("not_highlight", "insufficient_evidence")) {
            JSONObject response = JSON.parseObject("{\"reviews\":[{\"keep\":false,\"outcome\":\"" + outcome + "\",\"score\":3}]}");
            Decision decision = protocol.decodeDetail(response);
            assertFalse(decision.isHighlight()); assertEquals(outcome, decision.getOutcome()); assertEquals(3, decision.getScore(), 0);
        }
        JSONObject single = reply("line-002", "line-004");
        single.getJSONArray("reviews").getJSONObject(0).remove("keep");
        assertTrue(protocol.decodeDetail(single).isHighlight());
        JSONObject contradiction = reply("line-002", "line-004");
        contradiction.getJSONArray("reviews").getJSONObject(0).put("outcome", "not_highlight");
        reject(protocol, contradiction);
    }

    @Test public void multipleIndependentNegativeJudgementsAreValidBusinessResults() throws Exception {
        DialogueReviewProtocol protocol = protocol(evidence());
        JSONObject response = JSON.parseObject("{\"reviews\":[{\"keep\":false,\"outcome\":\"not_highlight\",\"score\":3},"
                + "{\"keep\":false,\"outcome\":\"insufficient_evidence\",\"score\":1}]}");
        List<Decision> results = protocol.decodeProposals(response); assertEquals(2, results.size());
        assertEquals("not_highlight", results.get(0).getOutcome()); assertEquals("insufficient_evidence", results.get(1).getOutcome());
    }

    @Test public void unknownTruncatedDuplicatedOrUnretainedReferencesAreProtocolErrors() throws Exception {
        DialogueReviewProtocol protocol = protocol(evidence());
        reject(protocol, reply("line-2", "line-004")); reject(protocol, reply("line-002", "unknown"));
        reject(protocol, reply("line-002", "line-002"));
        JSONObject missing = reply("line-002", "line-004");
        missing.getJSONArray("reviews").getJSONObject(0).put("payoffId", "line-003"); reject(protocol, missing);
        JSONObject wrongScore = reply("line-002", "line-004");
        wrongScore.getJSONArray("reviews").getJSONObject(0).put("score", "8"); reject(protocol, wrongScore);
        JSONObject unknownKind = reply("line-002", "line-004");
        unknownKind.getJSONArray("reviews").getJSONObject(0).put("contrastKind", "FAKE"); reject(protocol, unknownKind);
    }

    @Test public void proposalBatchAndDetailCardinalityAreBounded() throws Exception {
        DialogueReviewProtocol protocol = protocol(evidence()); JSONObject response = reply("line-002", "line-004");
        Object row = response.getJSONArray("reviews").get(0);
        response.getJSONArray("reviews").add(row); assertEquals(2, protocol.decodeProposals(response).size());
        try { protocol.decodeDetail(response); fail("Multiple detail reviews accepted"); } catch (IOException expected) { }
        response.getJSONArray("reviews").add(row); response.getJSONArray("reviews").add(row); reject(protocol, response);
        reject(protocol, JSON.parseObject("{\"reviews\":[]}"));
    }

    @Test public void malformedSourceTimingCannotBeSilentlyTreatedAsNoDialogue() {
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(30, "fixture", Collections.singletonList(
                AsrSegment.builder().startTime(4).endTime(4).text("invalid source span").build()), Collections.emptyList());
        try { protocol(evidence); fail("Invalid source timing was hidden"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("speech timing")); }
    }

    @Test public void unusableLegacySpeechReferencesCannotCreateAZeroLengthMediaRequest() throws Exception {
        HighlightEvidence evidence = evidence(); Decision decision = protocol(evidence).decodeDetail(reply("line-002", "line-004"));
        decision.getAction().setSpeechEvidenceIds(Collections.singletonList("unknown-source"));
        HighlightClipReview rejected = new HighlightClipReview(new File("fixture.mp4"), decision, evidence,
                Collections.emptyMap(), "dialogue-001");
        assertFalse(rejected.isAccepted()); assertEquals("missing_dialogue_evidence", rejected.getValidationIssue());
        assertTrue(rejected.getOutputIntervals().isEmpty()); assertEquals(0, rejected.getOutputDuration(), 0);
    }

    @Test public void sourceAliasIndexSurvivesTheFinalAuditArchive() throws Exception {
        Path root = Files.createTempDirectory("dialogue-audit-");
        try {
            Path work = Files.createDirectory(root.resolve("work"));
            Files.write(work.resolve("speech-index.json"), JSON.toJSONBytes(protocol(evidence()).getSpeechIndex()));
            File target = root.resolve("audit.zip").toFile(); new HighlightReviewCheckpoint().archiveAudits(work.toFile(), target);
            try (ZipFile zip = new ZipFile(target)) { assertNotNull(zip.getEntry("speech-index.json")); }
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.delete(file);
                }
            }
        }
    }

    private HighlightEvidence evidence() {
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(30, "fixture", Arrays.asList(
                AsrSegment.builder().startTime(0).endTime(1).text("开播了").build(),
                AsrSegment.builder().startTime(2).endTime(5).text("我已经照图纸装好了").build(),
                AsrSegment.builder().startTime(8).endTime(10).text("喝口水").build(),
                AsrSegment.builder().startTime(20).endTime(23).text("那多出来的一袋螺丝是什么").build()), Collections.emptyList());
        return evidence;
    }
    private DialogueReviewProtocol protocol(HighlightEvidence evidence) {
        return new DialogueReviewProtocol(evidence, new HighlightContentContext(HighlightGame.LOL, "neutral fixture"));
    }
    private JSONObject reply(String setup, String payoff) {
        return JSON.parseObject("{\"reviews\":[{\"keep\":true,\"outcome\":\"highlight\",\"score\":8,"
                + "\"contrastKind\":\"EXPOSED_MISUNDERSTANDING\",\"speechEvidenceIds\":[\"" + setup + "\",\"" + payoff
                + "\"],\"setupId\":\"" + setup + "\",\"payoffId\":\"" + payoff + "\"}]}");
    }
    private void reject(DialogueReviewProtocol protocol, JSONObject response) throws Exception {
        try { protocol.decodeProposals(response); fail("Invalid source protocol accepted"); } catch (IOException expected) { }
    }

    @Test public void onlyDistinctSuppliedSpeechIdsCanDirectVisualSampling() throws Exception {
        DialogueReviewProtocol dialogue = protocol(evidence());
        JSONObject batch = reply("line-002", "line-004");
        batch.put("visualLineIds", Collections.singletonList("line-002"));
        assertEquals(dialogue.getSpeechIndex().get("line-002"), dialogue.visualCues(batch).get(0));
        batch.put("visualLineIds", Arrays.asList("line-002", "line-004", "line-003"));
        assertEquals(Arrays.asList(dialogue.getSpeechIndex().get("line-002"), dialogue.getSpeechIndex().get("line-004")),
                dialogue.visualCues(batch));
        for (String[] ids : new String[][]{{"line-999"}, {"line-001", "line-001"}, {"line-001", "line-002", "line-999"},
                {"line-001", "line-002", "line-001"}}) {
            batch.put("visualLineIds", Arrays.asList(ids));
            try { dialogue.visualCues(batch); fail("Invalid cue accepted"); }
            catch (IOException expected) { assertTrue(expected.getMessage().contains("visual cue")); }
        }
    }
}
