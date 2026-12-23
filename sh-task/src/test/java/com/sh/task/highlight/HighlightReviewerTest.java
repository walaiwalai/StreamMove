package com.sh.task.highlight;

import com.sh.task.model.HighlightContentContext;
import com.sh.common.delivery.HighlightReviewPolicy;
import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightEvidence;
import com.sh.task.service.AsrService;
import com.sh.task.service.LlmService;
import com.sh.task.model.GameFrameDetection.LolFrameDetection;
import com.sh.task.service.StreamDetectClient;
import com.alibaba.fastjson.*;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.sh.task.model.AsrSegment;
import com.sh.common.delivery.HighlightGame;
import com.sh.task.model.HighlightClipReview.*;
import com.sh.task.model.HighlightEvidence.*;
import dev.langchain4j.data.message.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.*;
import static com.sh.task.ReviewPolicyFixture.policy;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class HighlightReviewerTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    private HighlightReviewer reviewer;
    private LlmService llm;
    private AsrService asr;
    private GameHighlightRules rules;
    private File work;
    private File image;

    @Test public void validReviewAndSelectionSurviveARetryWithoutNewModelCalls() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), true));
        InputMapping input = mapping("resume.mp4");
        List<HighlightClipReview> first = reviewer.review(input, work, rules, context());
        assertTrue(first.get(0).isAccepted());
        List<HighlightClipReview> resumed = reviewer.review(input, work, rules, context());
        assertEquals(first.get(0).getStart(), resumed.get(0).getStart(), 0);
        assertEquals(JSON.toJSONString(first, SerializerFeature.MapSortField,
                        SerializerFeature.DisableCircularReferenceDetect),
                JSON.toJSONString(resumed, SerializerFeature.MapSortField,
                        SerializerFeature.DisableCircularReferenceDetect));
        verify(llm, times(1)).chat(anyList());
        List<HighlightClipReview> selected = reviewer.select(first, work, policy(), context());
        assertEquals(selected.get(0).getClipId(), reviewer.select(resumed, work, policy(), context()).get(0).getClipId());
        verify(llm, times(1)).chat(anyList());
    }

    @Test public void changedSamplingInputsInvalidateTheWholeReview() throws Exception {
        when(rules.interpret(anyList())).thenReturn(new HighlightEvidence(Collections.emptyList(), Collections.emptyList()));
        when(llm.chat(anyList())).thenReturn(response("{\"keep\":false,\"score\":2,\"outcome\":\"not_highlight\","
                + "\"actor\":\"unknown\",\"kind\":\"ORDINARY\",\"reason\":\"no concrete operation\"}"));
        InputMapping input = mapping("cues.mp4");
        reviewer.review(input, work, rules, context());
        input.setEventSeconds(Collections.singletonList(77.0));
        reviewer.review(input, work, rules, context());
        input.setReactionSeconds(Collections.singletonList(55.0));
        reviewer.review(input, work, rules, context());
        assertEquals(12, read("review/cues/action-001/request.json").getJSONObject("inputIndex").size());
        input.setDuration(99);
        reviewer.review(input, work, rules, context());
        reviewer.review(input, work, rules, context());
        verify(llm, times(4)).chat(anyList());
    }

    @Test public void candidateWithoutOcrResultStillReceivesAVisualReview() throws Exception {
        when(rules.interpret(anyList())).thenReturn(new HighlightEvidence(Collections.emptyList(), Collections.emptyList()));
        when(llm.chat(anyList())).thenReturn(response("{\"keep\":false,\"score\":2,\"outcome\":\"not_highlight\",\"actor\":\"unknown\",\"kind\":\"ORDINARY\",\"reason\":\"no concrete operation\"}"));
        InputMapping input = mapping("no-hud.mp4");
        input.setTimelineOrigin(new TimelineOrigin("local-task-id", 100));
        List<HighlightClipReview> reviews = reviewer.review(input, work, rules, context());
        assertEquals(1, reviews.size());
        assertFalse(reviews.get(0).isAccepted());
        JSONObject request = read("review/no-hud/action-001/request.json");
        assertFalse(request.getJSONArray("text").toJSONString().contains("local-task-id"));
        assertEquals("local-task-id", reviews.get(0).getEvidence().getTimelineOrigin().getRecordingId());
        assertEquals(6, request.getJSONObject("inputIndex").size());
        assertTrue(request.toJSONString().contains("战斗和喜剧"));
        verify(llm, times(1)).chat(anyList());
    }

    @Test public void independentDialogueDiscoveryKeepsTheExchangeWithoutGameAnchorsAndResumesItsVerifiedResult() throws Exception {
        when(rules.interpret(anyList())).thenReturn(new HighlightEvidence(Collections.emptyList(), Collections.emptyList()));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Arrays.asList(
                AsrSegment.builder().startTime(0).endTime(1).text("开播了").build(),
                AsrSegment.builder().startTime(2).endTime(5).text("我已经照图纸装好了").build(),
                AsrSegment.builder().startTime(8).endTime(10).text("喝口水").build(),
                AsrSegment.builder().startTime(20).endTime(23).text("那多出来的一袋螺丝是什么").build()));
        when(llm.chat(anyList())).thenAnswer(call -> {
            List<Content> blocks = call.getArgument(0);
            String text = ((TextContent)blocks.get(0)).text();
            if (!text.contains("contrastKind:")) { return answer(blocks, false); }
            boolean background = blocks.stream().anyMatch(block -> block instanceof ImageContent);
            String setup = background ? "line-001" : "line-002", payoff = background ? "line-003" : "line-004";
            return response("{\"reviews\":[{\"keep\":true,\"outcome\":\"highlight\",\"score\":8,"
                    + "\"contrastKind\":\"EXPOSED_MISUNDERSTANDING\",\"speechEvidenceIds\":[\"" + setup + "\",\"" + payoff
                    + "\"],\"setupId\":\"" + setup + "\",\"payoffId\":\"" + payoff + "\"}]}");
        });
        InputMapping input = mapping("dialogue.mp4"); List<HighlightClipReview> first = reviewer.review(input, work, rules, context());
        HighlightClipReview dialogue = first.stream().filter(clip -> "dialogue-001".equals(clip.getActionDirectory())).findFirst().get();
        assertTrue(dialogue.isAccepted()); assertEquals("unknown", dialogue.getDecision().getActor());
        assertNull(dialogue.getDecision().getCoreEvidenceId()); assertEquals(10, dialogue.getOutputDuration(), 0);
        assertEquals(2, dialogue.outputEvidence().getSpeechEvidence().size());
        assertEquals(0, dialogue.outputEvidence().getObservedSelfKills());
        assertTrue(new File(work, "review/dialogue/dialogues/speech-index.json").isFile());
        assertTrue(new File(work, "review/dialogue/dialogues/validation.json").isFile());
        assertTrue(new File(work, "review/dialogue/dialogue-001/detail/speech-index.json").isFile());
        JSONObject request = read("review/dialogue/dialogue-001/detail/request.json");
        assertTrue(request.getJSONObject("inputIndex").size() <= 4);
        assertEquals(first.size(), reviewer.review(input, work, rules, context()).size());
        verify(llm, times(3)).chat(anyList());
    }

    @Test public void verifiedReversalBeatsTheSameExchangeWithTheGameCutOutAndSurvivesResume() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Arrays.asList(
                AsrSegment.builder().startTime(3).endTime(5).text("这回合我只负责看热闹").build(),
                AsrSegment.builder().startTime(18).endTime(21).text("怎么看着看着我拿了两个人头").build()));
        when(llm.chat(anyList())).thenAnswer(call -> {
            List<Content> blocks = call.getArgument(0);
            String prompt = ((TextContent) blocks.get(0)).text();
            if (!prompt.contains("contrastKind:")) { return jointDialogue(blocks, prompt); }
            String bridge = "";
            if (blocks.size() > 1) {
                assertTrue(prompt.contains("frame-00002"));
                bridge = ",gameFrameId:'frame-00002'";
            }
            JSONObject batch = JSON.parseObject("{reviews:[{outcome:'highlight',score:8,contrastKind:'ROLE_REVERSAL',"
                    + "speechEvidenceIds:['line-001','line-002'],setupId:'line-001',payoffId:'line-002'" + bridge + "}]}");
            return response(batch.toJSONString());
        });
        InputMapping input = mapping("reversal.mp4");
        for (int run = 0; run < 2; run++) {
            List<HighlightClipReview> reviews = reviewer.review(input, work, rules, context());
            assertEquals(2, reviews.stream().filter(HighlightClipReview::isAccepted).count());
            HighlightClipReview shortCut = reviews.stream().filter(row -> row.getOutputIntervals().size() == 2).findFirst().get();
            assertEquals(0, shortCut.outputEvidence().getObservedSelfKills());
            HighlightClipReview selected = reviewer.select(reviews, work, policy(), context()).get(0);
            assertTrue(selected.isDialogueDriven());
            assertEquals("frame-00002", selected.getDecision().getAction().getComicBasis().getGameFrameId());
            assertEquals(10, selected.getInputIndex().get("frame-00002").getPts(), 0);
            assertEquals(1, selected.getOutputIntervals().size());
            assertEquals(2, selected.getStart(), 0);
            assertEquals(22, selected.getEnd(), 0);
            assertEquals(2, selected.outputEvidence().getObservedSelfKills());
            HighlightReviewPolicy limited = policy();
            limited.setMaxTotalSeconds(19);
            assertTrue(reviewer.select(reviews, work, limited, context()).isEmpty());
            HighlightClipReview otherSource = new HighlightClipReview(new File("other.mp4"), shortCut.getDecision(),
                    shortCut.getEvidence(), shortCut.getInputIndex(), shortCut.getActionDirectory());
            assertEquals(Collections.singletonList(otherSource),
                    reviewer.select(Arrays.asList(selected, otherSource), work, limited, context()));
        }
        verify(llm, times(3)).chat(anyList());
    }

    /** 综合审片引用同一对原句，沿用该入口的原始语音编号。 */
    private JSONObject jointDialogue(List<Content> blocks, String prompt) {
        JSONObject joint = JSON.parseObject(answer(blocks, true).getString("finalResponse"));
        JSONArray lines = JSON.parseObject(prompt.substring(prompt.indexOf("结构化证据：") + "结构化证据：".length()))
                .getJSONArray("speechEvidence");
        String setup = lines.getJSONObject(0).getString("id"), payoff = lines.getJSONObject(1).getString("id");
        joint.put("kind", "COMIC_MOMENT");
        JSONObject action = joint.getJSONObject("action");
        action.put("type", "DIALOGUE_PAYOFF");
        action.put("speechEvidenceIds", Arrays.asList(setup, payoff));
        ComicBasis basis = new ComicBasis();
        basis.setRelation(ComicRelation.DIALOGUE_EXCHANGE);
        basis.setSetupId(setup);
        basis.setPayoffId(payoff);
        action.put("comicBasis", basis);
        return response(joint.toJSONString());
    }

    @Before public void setup() throws Exception {
        reviewer = new HighlightReviewer(); llm = mock(LlmService.class); asr = mock(AsrService.class);
        rules = mock(GameHighlightRules.class); work = temp.newFolder("work"); image = temp.newFile("frame.jpg");
        ImageIO.write(new BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB), "jpg", image);
        FfmpegFrameExtractor extractor = mock(FfmpegFrameExtractor.class);
        when(extractor.evidence(any(), anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(call -> {
            List<FfmpegFrameExtractor.EvidenceFrame> frames = new ArrayList<>();
            double from = call.getArgument(1), to = call.getArgument(2), step = call.getArgument(3);
            Constructor<FfmpegFrameExtractor.EvidenceFrame> c = FfmpegFrameExtractor.EvidenceFrame.class
                    .getDeclaredConstructor(double.class, File.class); c.setAccessible(true);
            for (double t = from; t < to; t += step) { frames.add(c.newInstance(t, image)); }
            return frames;
        });
        StreamDetectClient streamDetectClient = mock(StreamDetectClient.class);
        when(streamDetectClient.detectFrames(any(), anyList())).thenReturn(Collections.singletonList(new LolFrameDetection()));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Collections.emptyList());
        when(rules.instructions()).thenReturn("检查手工组装中的可见操作，输入只是中性素材。");
        HighlightModelClient model = new HighlightModelClient(); set(model, "llm", llm);
        HighlightEditPlanner planner = mock(HighlightEditPlanner.class);
        when(planner.refine(any(HighlightClipReview.class), any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
        inject("editPlanner", planner);
        inject("model", model); inject("checkpoint", new HighlightReviewCheckpoint()); inject("asr", asr); inject("streamDetectClient", streamDetectClient); inject("frameExtractor", extractor);
    }

    @Test public void everyIndependentActionIsReviewedBeforeOutputQuotaIsApplied() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10, 70));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), true));
        HighlightReviewPolicy policy = policy(); policy.setMaxClips(1);
        List<HighlightClipReview> result = reviewer.review(mapping("two.mp4"), work, rules, context());
        assertEquals(2, result.size()); assertTrue(result.get(0).isAccepted()); assertTrue(result.get(1).isAccepted());
        verify(llm, times(2)).chat(anyList());
        assertTrue(new File(work, "review/two/action-002/validation.json").isFile());
    }

    @Test public void fullySpectatedCandidateStillChecksDialogueWithoutCreditingBattle() throws Exception {
        Event spectator = GameHighlightRules.event("operation", "spectated", "part", 10, 9);
        when(rules.interpret(anyList())).thenReturn(new HighlightEvidence(Collections.singletonList(spectator), Collections.singletonList(new BlockedInterval(0, 100))));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), false));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Collections.singletonList(
                AsrSegment.builder().startTime(5).endTime(7).text("普通对白").build()));
        List<HighlightClipReview> reviews = reviewer.review(mapping("spectated.mp4"), work, rules, context());
        assertTrue(reviews.isEmpty());
        assertFalse(new File(work, "review/spectated/action-001/request.json").exists());
        assertTrue(new File(work, "review/spectated/dialogues/request.json").isFile());
        verify(llm, times(1)).chat(anyList()); verify(asr, times(1)).transcribeSegment(any(), anyInt(), anyInt());

    }

    @Test public void contradictoryLegacyDecisionCannotPromoteARejectedMoment() throws Exception {
        JSONObject reply = new JSONObject();
        reply.put("outcome", "highlight");
        reply.put("keep", false);
        try {
            HighlightModelClient.outcome(reply);
            fail("Conflicting model decisions must not qualify");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("outcome")); }
    }

    @Test public void anchorsProduceDynamicBoundsAndRawModelReplyRemainsUnchanged() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), true));
        HighlightClipReview result = reviewer.review(mapping("assembly.mp4"), work, rules, context()).get(0);
        assertEquals(6, result.getStart(), .001); assertEquals(15, result.getEnd(), .001);
        JSONObject raw = JSON.parseObject(read("review/assembly/action-001/response.json").getString("finalResponse"));
        assertFalse(raw.containsKey("start")); assertFalse(raw.containsKey("end"));
        assertEquals("candidate-event-evidence-v24", read("review/assembly/action-001/request.json").getString("promptVersion"));
    }

    @Test public void modelReceivesBoundedReactionCountsAndOneTranscriptCopyInsteadOfRawChatRows() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), false));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Collections.singletonList(
                AsrSegment.builder().startTime(5).endTime(7).text("ONE_COPY_ASR").build()));
        InputMapping input = mapping("chat-budget.mp4"); List<ChatLine> chat = new ArrayList<>();
        for (int index = 0; index < 1050; index++) {
            ChatLine row = new ChatLine(); row.setSecond(10);
            row.setText(index < 1000 ? "repeated" : "other-" + index); chat.add(row);
        }
        input.setChat(chat); reviewer.review(input, work, rules, context());
        String text = read("review/chat-budget/action-001/request.json").getJSONArray("text").getString(0);
        JSONObject facts = JSON.parseObject(text.substring(text.indexOf("\n结构化证据：") + "\n结构化证据：".length()));
        assertEquals(24, facts.getJSONArray("chat").size());
        assertEquals(1000, facts.getJSONArray("chat").getJSONObject(0).getIntValue("count"));
        assertFalse(facts.getJSONArray("chat").getJSONObject(0).containsKey("candidateId"));
        assertFalse(facts.containsKey("asr")); assertEquals(1, facts.getJSONArray("speechEvidence").size());
        assertTrue(text.contains("最多" + Action.MAX_DESCRIPTION_LENGTH + "个字符"));
        assertEquals(1050, input.getChat().size());
    }

    @Test public void laterUnrelatedSpeechAndDeathStayOutsideTheEarlierRequest() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10, 70));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Arrays.asList(
                AsrSegment.builder().startTime(5).endTime(7).text("CURRENT_ACTION").build(),
                AsrSegment.builder().startTime(70).endTime(72).text("LATER_ACTION").build()));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), false));
        reviewer.review(mapping("scope.mp4"), work, rules, context());
        String text = read("review/scope/action-001/request.json").getJSONArray("text").getString(0);
        assertTrue(text.contains("CURRENT_ACTION")); assertFalse(text.contains("LATER_ACTION"));
        String whole = read("review/scope/dialogues/request.json").getJSONArray("text").getString(0);
        assertTrue(whole.contains("CURRENT_ACTION")); assertTrue(whole.contains("LATER_ACTION"));
        verify(llm, times(3)).chat(anyList());
    }

    @Test public void verifiedMechanicalActionDoesNotTriggerASecondPass() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), true));
        reviewer.review(mapping("dense.mp4"), work, rules, context());
        assertFalse(new File(work, "review/dense/action-001/detail/request.json").exists());
        verify(llm, times(1)).chat(anyList());
    }

    @Test public void overviewRetainsIntermediateResultsInsteadOfOnlyShowingTheLastKill() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10, 15, 20));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), true));
        reviewer.review(mapping("results.mp4"), work, rules, context());
        JSONObject index = read("review/results/action-001/request.json").getJSONObject("inputIndex");
        Set<Double> supplied = new HashSet<>();
        for (Object row : index.values()) { supplied.add(((JSONObject)row).getDoubleValue("pts")); }
        assertTrue(supplied.containsAll(Arrays.asList(10d, 15d, 20d)));
        assertTrue(supplied.size() <= 12);
    }

    @Test public void detailSearchesThePreviousDisplayedFrameGapRatherThanOnlyOneSecond() throws Exception {
        HighlightClipReview review = clip("bracket.mp4", 8);
        Map<String, ImageEvidence> input = new LinkedHashMap<>(review.getInputIndex());
        input.put("earlier", new ImageEvidence(2, image.toString(), "digest"));
        review = new HighlightClipReview(review.getSource(), review.getDecision(), review.getEvidence(), input, "action-001");
        Method method = HighlightReviewer.class.getDeclaredMethod(
                "detailSamples", File.class, HighlightClipReview.class, List.class, File.class);
        method.setAccessible(true);
        List<Frame> frames = (List<Frame>) method.invoke(reviewer, review.getSource(), review,
                Collections.emptyList(), new File(work, "bracket"));
        assertTrue(frames.stream().anyMatch(frame -> frame.getPts() >= 2 && frame.getPts() < 5));
    }

    @Test public void verifiedSequenceOutranksOrdinarySingleAndDoesNotCallComparisonModel() throws Exception {
        HighlightClipReview low = clip("single.mp4", 10);
        HighlightClipReview high = clip("sequence.mp4", 8);
        HighlightReviewPolicy policy = policy();
        policy.setMaxClips(1);
        assertEquals(Collections.singletonList(high), reviewer.select(Arrays.asList(low, high), work, policy, context()));
        verifyZeroInteractions(llm);
    }

    /** 题眼在质量门槛之后排序，低分不会因为有结构化证据获得豁免。 */
    @Test public void verifiedFocusLeadsOnlyAfterPassingScoreThreshold() throws Exception {
        HighlightClipReview higher = clip("sequence.mp4", 8);
        HighlightClipReview base = clip("detail.mp4", 7);
        Event first = GameHighlightRules.event("defusing", "self", "spike", 8, 7);
        Event second = GameHighlightRules.event("defusing", "teammate", "spike", 10, 9);
        Event outcome = GameHighlightRules.event("round_result", "round", "spike", 12, 11);
        first.setPressure(true); outcome.setOutcome(true);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(first, second, outcome), Collections.emptyList());
        evidence.attachMedia(60, "detail.mp4", Collections.emptyList(), Collections.emptyList());
        Decision decision = base.getDecision(); decision.setKind(Kind.OBJECTIVE_PLAY); decision.setScore(7d);
        HighlightClipReview detail = new HighlightClipReview(base.getSource(), decision, evidence, base.getInputIndex(), "a");
        assertTrue(detail.getValidationIssue(), detail.isAccepted());
        HighlightReviewPolicy policy = policy(); policy.setMaxClips(1);
        List<HighlightClipReview> choices = Arrays.asList(higher, detail);
        assertEquals(Collections.singletonList(detail), reviewer.select(choices, work, policy, context()));
        policy.setMinScore(8);
        assertEquals(Collections.singletonList(higher), reviewer.select(choices, work, policy, context()));
        verifyZeroInteractions(llm);
    }

    @Test public void noVisualPlanRequestedForAnIneligibleClip() throws Exception {
        assertTrue(reviewer.select(Collections.singletonList(clip("single.mp4", 10)), work, policy(), context()).isEmpty());
        verifyZeroInteractions(llm);
    }

    @Test public void auditWriteFailureCannotReplaceThePrimaryModelError() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10));
        IllegalStateException primary = new IllegalStateException("Model fixture unavailable");
        when(llm.chat(anyList())).thenAnswer(call -> {
            Path directory = new File(work, "review/audit/action-001").toPath();
            for (String file : Arrays.asList("request.json", "response.json", "validation.json")) {
                Files.delete(directory.resolve(file));
            }
            Files.delete(directory);
            Files.write(directory, new byte[0]);
            throw primary;
        });
        try { reviewer.review(mapping("audit.mp4"), work, rules, context()); fail("model error swallowed"); }
        catch (IllegalStateException error) { assertSame(primary, error); assertEquals(1, error.getSuppressed().length); }
    }

    @Test public void literalModelTimesAreProtocolErrorsAndRemainAudited() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10));
        when(llm.chat(anyList())).thenReturn(response("{\"keep\":true,\"score\":8,\"actor\":\"self\",\"kind\":\"MECHANICAL_OUTPLAY\",\"reason\":\"visible\",\"start\":1}"));
        try { reviewer.review(mapping("invalid.mp4"), work, rules, context()); fail("literal times accepted"); }
        catch (IOException expected) { }
        assertEquals("invalid_evidence", read("review/invalid/action-001/validation.json").getString("state"));
    }

    private HighlightClipReview clip(String name, double score) throws Exception {
        File source = temp.newFile(name); HighlightEvidence evidence = evidence(10);
        evidence.getEvents().get(0).setDeltaKills(name.equals("sequence.mp4") ? 2 : 1);
        evidence.attachMedia(100, name, Collections.emptyList(), Collections.emptyList());
        Map<String, ImageEvidence> images = new LinkedHashMap<>();
        images.put("start", new ImageEvidence(6, image.toString(), "digest"));
        images.put("core", new ImageEvidence(10, image.toString(), "digest"));
        images.put("end", new ImageEvidence(13, image.toString(), "digest"));
        Decision d = JSON.parseObject("{\"keep\":true,\"outcome\":\"highlight\",\"actor\":\"self\",\"kind\":\"MECHANICAL_OUTPLAY\",\"reason\":\"visible operation\",\"evidenceIds\":[\"start\",\"core\",\"end\"],\"startEvidenceId\":\"start\",\"coreEvidenceId\":\"core\",\"endEvidenceId\":\"end\",\"lifeStates\":[{\"evidenceId\":\"core\",\"state\":\"unknown\"},{\"evidenceId\":\"end\",\"state\":\"unknown\"}]}", Decision.class);
        d.setScore(score); d.setAction(action(d.getEvidenceIds())); return new HighlightClipReview(source, d, evidence, images, "action-001");
    }

    private JSONObject answer(List<Content> blocks, boolean keep) {
        for (Content block : blocks) {
            if (block instanceof TextContent && ((TextContent) block).text().contains("contrastKind:")) {
                return response("{\"reviews\":[{\"keep\":false,\"outcome\":\"not_highlight\",\"score\":3}]}");
            }
            if (block instanceof TextContent && ((TextContent) block).text().contains("\"contextEnd\":100.0")) { keep = false; }
        }
        NavigableMap<Double, String> ids = new TreeMap<>();
        for (Content block : blocks) {
            if (!(block instanceof TextContent)) { continue; }
            String text = ((TextContent)block).text();
            if (!text.startsWith("图片编号=")) { continue; }
            ids.put(Double.valueOf(text.substring(text.indexOf("真实PTS=") + 6)), text.substring(5, text.indexOf(',')));
        }
        double core = ids.containsKey(10d) ? 10 : 70;
        JSONObject reply = new JSONObject(); reply.put("score", keep ? 8 : 4);
        reply.put("outcome", keep ? "highlight" : "not_highlight"); reply.put("actor", "self");
        reply.put("kind", keep ? "MECHANICAL_OUTPLAY" : "ORDINARY"); reply.put("reason", "visible assembly operation");
        if (keep) {
            String start = ids.floorEntry(core - 4).getValue(), end = ids.ceilingEntry(core + 3).getValue();
            reply.put("startEvidenceId", start); reply.put("coreEvidenceId", ids.get(core)); reply.put("endEvidenceId", end);
            reply.put("evidenceIds", Arrays.asList(start, ids.get(core), end));
            reply.put("lifeStates", Arrays.asList(check(ids.get(core)), check(end)));
        }
        if (keep) { reply.put("action", action(reply.getJSONArray("evidenceIds").toJavaList(String.class))); }
        return response(reply.toJSONString());
    }

    private LifeCheck check(String id) { LifeCheck check = new LifeCheck(); check.setEvidenceId(id); check.setState("unknown"); return check; }
    private HighlightEvidence evidence(double... times) {
        List<Event> events = new ArrayList<>();
        for (double time : times) {
            Event event = GameHighlightRules.event("assembly", "self", "part", time, time);
            event.setDeltaKills(2);
            events.add(event);
        }
        return new HighlightEvidence(events, Collections.emptyList());
    }
    private InputMapping mapping(String name) throws Exception {
        File video = temp.newFile(name); InputMapping m = new InputMapping(); m.setFile(video.getCanonicalPath());
        m.setBytes(video.length()); m.setModified(video.lastModified()); m.setDuration(100); return m;
    }
    private JSONObject read(String path) throws Exception { return JSON.parseObject(new String(Files.readAllBytes(new File(work,path).toPath()), "UTF-8")); }
    private JSONObject response(String text) { JSONObject j = new JSONObject(); j.put("finishReason", "STOP"); j.put("finalResponse", text); return j; }
    private void inject(String name, Object value) throws Exception {
        Field f = HighlightReviewer.class.getDeclaredField(name); f.setAccessible(true); f.set(reviewer, value);
    }
    private HighlightContentContext context() { return new HighlightContentContext(HighlightGame.LOL, "fixture creator"); }
    private Action action(List<String> ids) {
        Action action = new Action(); action.setType(ActionType.POSITIONING);
        action.setDescription("Visible position adjustment"); action.setEvidenceIds(new ArrayList<>(ids)); return action;
    }
    private void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field); f.setAccessible(true); f.set(target, value);
    }

    @Test public void laterSpeechAndSettlementGetTheirOwnImagesOutsideCombat() throws Exception {
        settlementReview(AsrSegment.builder().startTime(57).endTime(60).text("我应该赶得上").build(), 7);
        reviewer.review(mapping("outcome.mp4"), work, rules, context());
        JSONObject frames = read("review/outcome/action-002/request.json").getJSONObject("inputIndex");
        Set<Double> times = new HashSet<>();
        for (Object frame : frames.values()) { times.add(((JSONObject) frame).getDoubleValue("pts")); }
        assertTrue(times.toString(), times.containsAll(Arrays.asList(57d, 73d, 74d, 75d, 87d)));
        assertFalse(times.contains(7d));
        verify(llm, times(3)).chat(anyList());
    }

    @Test public void speechExtendingIntoNextSessionCannotTriggerSettlementReview() throws Exception {
        settlementReview(AsrSegment.builder().startTime(86).endTime(94).text("这次不行，下次再来").build(), 7);
        reviewer.review(mapping("late.mp4"), work, rules, context());
        verify(llm, times(2)).chat(anyList());
    }

    @Test public void earlierCombatCannotCrowdTheSetupAndLastOperationOutOfSettlementReview() throws Exception {
        settlementReview(AsrSegment.builder().startTime(65).endTime(68).text("我应该赶得上").build(),
                50, 51, 53, 55, 56, 58, 60, 61, 62, 64);
        reviewer.review(mapping("busy.mp4"), work, rules, context());
        JSONObject frames = read("review/busy/action-002/request.json").getJSONObject("inputIndex");
        Set<Double> times = new HashSet<>();
        for (Object frame : frames.values()) { times.add(((JSONObject) frame).getDoubleValue("pts")); }
        assertTrue(times.toString(), times.containsAll(Arrays.asList(65d, 73d, 74d, 75d, 87d)));
        assertTrue(times.size() <= 12);
    }

    @Test public void settlementAlreadyVisibleInCombatStillNeedsTheCompleteSetupLine() throws Exception {
        settlementReview(AsrSegment.builder().startTime(65).endTime(68).text("我应该赶得上").build(), 79);
        reviewer.review(mapping("overlap.mp4"), work, rules, context());
        JSONObject frames = read("review/overlap/action-002/request.json").getJSONObject("inputIndex");
        assertTrue(frames.values().stream().anyMatch(frame -> ((JSONObject) frame).getDoubleValue("pts") == 65));
        verify(llm, times(3)).chat(anyList());
    }

    private void settlementReview(AsrSegment speech, int... combatTimes) throws Exception {
        List<Event> events = new ArrayList<>();
        for (int time : combatTimes) { events.add(GameHighlightRules.event("defeat", "self", "target" + time, time, time - 1)); }
        Event settlement = GameHighlightRules.event("session_result", "unknown", "result", 87, 86);
        Event boundary = GameHighlightRules.event("boundary", "unknown", "session", 87, 87);
        boundary.setSegment(1);
        events.add(settlement);
        events.add(boundary);
        when(rules.interpret(anyList())).thenReturn(new HighlightEvidence(events, Collections.emptyList(),
                Arrays.asList(LifeObservation.duringAction(74, 80, 80, 74), LifeObservation.duringAction(80, 0, 80, 74))));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Collections.singletonList(speech));
        when(llm.chat(anyList())).thenAnswer(call -> {
            List<Content> blocks = call.getArgument(0);
            return blocks.size() == 1 ? response("{\"visualLineIds\":[\"line-001\"],\"reviews\":[{\"outcome\":\"not_highlight\",\"score\":2}]}")
                    : answer(blocks, false);
        });
    }

    @Test public void dialogueHintPrecedesVisualReviewAndKeepsLaterOutcome() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence());
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Collections.singletonList(
                AsrSegment.builder().startTime(34).endTime(38).text("肯定不会掉下来").build()));
        when(llm.chat(anyList())).thenAnswer(call -> {
            List<Content> blocks = call.getArgument(0);
            if (blocks.size() == 1) {
                assertFalse(new File(work, "review/hint/action-001/request.json").exists());
                return response("{\"visualLineIds\":[\"line-001\"],\"reviews\":[{\"keep\":false,\"outcome\":\"not_highlight\",\"score\":2}]}");
            }
            return answer(blocks, false);
        });
        reviewer.review(mapping("hint.mp4"), work, rules, context());
        JSONObject frames = read("review/hint/action-001/request.json").getJSONObject("inputIndex");
        assertTrue(frames.size() <= 12);
        assertTrue(frames.values().stream().anyMatch(v -> ((JSONObject) v).getDoubleValue("pts") == 34));
        assertTrue(frames.values().stream().anyMatch(v -> ((JSONObject) v).getDoubleValue("pts") >= 46));
        verify(llm, times(2)).chat(anyList());
    }

    @Test public void rejectedOverviewStillCoversEveryKillAndDoesNotRequestDetails() throws Exception {
        when(rules.interpret(anyList())).thenReturn(evidence(10, 12, 14, 19, 21));
        when(llm.chat(anyList())).thenAnswer(call -> answer(call.getArgument(0), false));
        reviewer.review(mapping("chain.mp4"), work, rules, context());
        JSONObject frames = read("review/chain/action-001/request.json").getJSONObject("inputIndex");
        Set<Double> times = new HashSet<>();
        for (Object frame : frames.values()) { times.add(((JSONObject) frame).getDoubleValue("pts")); }
        assertTrue(times.containsAll(Arrays.asList(10d, 12d, 14d, 19d, 21d)));
        assertTrue(times.size() <= 12);
        verify(llm, times(1)).chat(anyList());
    }

    @Test public void singleOverviewCanKeepCombatAndComedyWithoutReaskingOrLosingEitherOnResume() throws Exception {
        HighlightEvidence observed = evidence(10, 12);
        for (Event event : observed.getEvents()) { event.setDeltaKills(1); }
        when(rules.interpret(anyList())).thenReturn(observed);
        when(llm.chat(anyList())).thenAnswer(call -> {
            JSONObject combat = JSON.parseObject(answer(call.getArgument(0), true).getString("finalResponse"));
            combat.put("kind", "MULTI_KILL");
            combat.getJSONObject("action").put("type", "CHAIN_KILLS");
            JSONObject comic = JSON.parseObject(combat.toJSONString());
            comic.put("kind", "COMIC_MOMENT");
            comic.getJSONObject("action").put("type", "VISUAL_REVERSAL");
            ComicBasis basis = new ComicBasis();
            basis.setRelation(ComicRelation.VISUAL_INCONGRUITY);
            basis.setSetupId(comic.getString("startEvidenceId"));
            basis.setPayoffId(comic.getString("endEvidenceId"));
            comic.getJSONObject("action").put("comicBasis", basis);
            combat.put("other", comic);
            return response(combat.toJSONString());
        });
        InputMapping input = mapping("joint.mp4");
        for (int attempt = 0; attempt < 2; attempt++) {
            List<HighlightClipReview> reviews = reviewer.review(input, work, rules, context());
            assertEquals(2, reviews.size());
            assertTrue(reviews.get(0).isAccepted());
            assertTrue(reviews.get(1).isAccepted());
            assertNotEquals(reviews.get(0).getClipId(), reviews.get(1).getClipId());
        }
        verify(llm, times(1)).chat(anyList());
    }

    @Test public void unrelatedSpeechAndLaterDeathCannotExtendTheCombatWindow() throws Exception {
        Event kill = GameHighlightRules.event("kill", "self", "part", 10, 9);
        Event death = GameHighlightRules.event("death", "self", "part", 77, 76);
        death.setEligible(false);
        death.setDeltaDeaths(1);
        when(rules.interpret(anyList())).thenReturn(new HighlightEvidence(Arrays.asList(kill, death), Collections.emptyList()));
        when(asr.transcribeSegment(any(), anyInt(), anyInt())).thenReturn(Collections.singletonList(
                AsrSegment.builder().startTime(75).endTime(78).text("LATER_ROUND").build()));
        when(llm.chat(anyList())).thenAnswer(call -> {
            List<Content> blocks = call.getArgument(0);
            if (blocks.size() == 1) {
                return response("{\"visualLineIds\":[\"line-001\"],\"reviews\":[{\"keep\":false,\"outcome\":\"not_highlight\",\"score\":2}]}");
            }
            return answer(blocks, true);
        });
        HighlightClipReview battle = reviewer.review(mapping("separate.mp4"), work, rules, context()).get(0);
        assertEquals(22, battle.getEvidence().getContextEnd(), .001);
        assertEquals(0, battle.getEvidence().getObservedSelfDeaths());
        assertFalse(read("review/separate/action-001/request.json").toJSONString().contains("LATER_ROUND"));
    }
}
