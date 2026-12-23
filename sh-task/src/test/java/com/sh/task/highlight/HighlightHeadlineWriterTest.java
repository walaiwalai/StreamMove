package com.sh.task.highlight;
import com.sh.task.model.HighlightContentContext;
import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightEvidence;
import com.sh.task.model.HighlightFocus;
import com.sh.task.model.OcrTextDetection;
import com.sh.task.service.StreamDetectClient;
import dev.langchain4j.data.message.ImageContent;
import com.alibaba.fastjson.*;
import com.sh.common.delivery.HighlightGame;
import com.sh.task.model.AsrSegment;
import com.sh.task.model.HighlightClipReview.*;
import com.sh.task.model.HighlightEvidence.*;
import com.sh.task.service.LlmService;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
public class HighlightHeadlineWriterTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    private HighlightHeadlineWriter writer;
    private LlmService llm;
    private File work;
    private File image;
    private StreamDetectClient streamDetectClient;
    private FfmpegFrameExtractor frames;
    @Test public void platformLimitIncludesTheEntireCreatorAndGamePrefix() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{title:'这波绕后把人都骗到了，最后那一下居然没拆成',focusId:'lead/action-001'}"),
                response("{candidates:[]}"));
        HighlightContentContext context = new HighlightContentContext(HighlightGame.VALORANT, "测试选手");
        assertEquals(context.title("精彩操作回放"), writer.write(context, Collections.singletonList(clip("lead.mp4", 9)), work).getTitle());
        assertTrue(new File(work, "headline/draft-revision/validation.json").isFile());
        verify(llm, times(2)).chat(anyList());
        assertFalse(new File(work, "headline/check/request.json").exists());
        HighlightContentContext longName = new HighlightContentContext(HighlightGame.LOL, "12345678901234567890123");
        assertEquals(longName.title("秀"), writer.write(longName, Collections.singletonList(clip("long.mp4", 9)), work).getTitle());
    }

    @Test public void unavailableModelCannotCreateAPlaceholderTitleOrReusableCheckpoint() throws Exception {
        when(llm.isEnabled()).thenReturn(false);
        HighlightHeadlineWriter.Headline result = writer.write(context(), Collections.singletonList(clip("lead.mp4", 9)), work);
        assertEquals(HighlightHeadlineWriter.Origin.MODEL_UNAVAILABLE, result.getOrigin());
        assertNull(result.getTitle());
        assertFalse(new File(work, "headline/checkpoint.json").exists());
        verify(llm, never()).chat(anyList());
    }

    /** 弹幕只能提示哪些原话引起呼应，不能把观众自己的说法写进标题事实。 */
    @Test public void headlineReceivesEchoedSpeechReferencesWithoutViewerClaims() throws Exception {
        HighlightClipReview original = clip("conversation.mp4", 8);
        List<HighlightEvidence.ChatLine> chat = new ArrayList<>();
        for (String text : Arrays.asList("说好拿金蛋", "这个位置真行", "这个位置刚好啊")) {
            HighlightEvidence.ChatLine line = new HighlightEvidence.ChatLine();
            line.setSecond(9 + chat.size());
            line.setText(text);
            chat.add(line);
        }
        HighlightEvidence evidence = new HighlightEvidence(original.getEvidence().getEvents(), Collections.emptyList());
        evidence.attachMedia(100, "fixture", Arrays.asList(
                AsrSegment.builder().startTime(1).endTime(3).text("OUTSIDE_SPEECH").build(),
                AsrSegment.builder().startTime(7).endTime(9).text("这个位置应该刚好").build(),
                AsrSegment.builder().startTime(60).endTime(63).text("LATER_SPEECH").build()), chat);
        HighlightClipReview scoped = new HighlightClipReview(original.getSource(), original.getDecision(), evidence,
                original.getInputIndex(), "action-001");
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"操作到最后，孔位居然反了！\",\"focusId\":\"conversation/action-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"complete visible reversal\"}"));
        writer.write(context(), Collections.singletonList(scoped), work);
        JSONObject request = read("headline/draft/request.json");
        String facts = String.join("\n", request.getJSONArray("text").toJavaList(String.class));
        assertTrue(facts.contains("这个位置应该刚好")); assertFalse(facts.contains("金蛋"));
        assertTrue(facts.contains("[\"speech-001\"]")); assertFalse(facts.contains("这个位置真行"));
        assertFalse(facts.contains("OUTSIDE_")); assertFalse(facts.contains("LATER_SPEECH"));
        assertEquals(12, request.getJSONObject("inputIndex").size());
        assertEquals(12, read("headline/check/request.json").getJSONObject("inputIndex").size());
        String checkFacts = String.join("\n", read("headline/check/request.json").getJSONArray("text").toJavaList(String.class));
        assertFalse(checkFacts.contains("金蛋")); assertFalse(checkFacts.contains("弹幕复述过的片内语句编号"));
        assertEquals(scoped.outputEvidence().getSpeechEvidence().get(0).getId(),
                read("headline/speech-index.json").getJSONObject("speech-001").getString("id"));
    }

    @Test public void headlineGetsTheCitedIntermediateOperationRatherThanOnlyStartCoreAndScoreboard() throws Exception {
        HighlightClipReview template = clip("process.mp4", 8); Decision d = template.getDecision();
        Map<String, ImageEvidence> images = new LinkedHashMap<>(template.getInputIndex());
        images.put("intermediate", new ImageEvidence(8, image.toString(), "digest"));
        d.getAction().setEvidenceIds(Arrays.asList("start", "intermediate", "core", "end"));
        HighlightClipReview process = new HighlightClipReview(template.getSource(), d, template.getEvidence(), images, "action-001");
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"绕个弯，孔位终于对上了！\",\"focusId\":\"process/action-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"visible process\"}"));
        writer.write(context(), Collections.singletonList(process), work);
        assertEquals(12, read("headline/draft/request.json").getJSONObject("inputIndex").size());
        assertTrue(read("headline/check/request.json").getJSONObject("inputIndex").containsKey("intermediate"));
    }

    @Test public void headlineAddsIndependentRetainedSceneTextAndActualEventTiming() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"这个孔位，怎么越装越歪？\",\"focusId\":\"lead/action-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"visible operation\"}"));
        HighlightClipReview selected = clip("lead.mp4", 9);
        writer.write(context(), Collections.singletonList(selected), work);
        JSONObject request = read("headline/draft/request.json");
        String facts = request.getJSONArray("text").getString(0);
        assertTrue(facts.contains("CURRENT_SCREEN"));
        assertTrue(facts.contains("\"firstSeen\":10.0"));
        assertTrue(facts.contains("\"lastSeen\":10.0"));
        JSONObject images = request.getJSONObject("inputIndex");
        List<Double> times = new ArrayList<>();
        for (String id : images.keySet()) {
            double pts = images.getJSONObject(id).getDoubleValue("pts");
            assertTrue(pts >= selected.getStart() && pts <= selected.getEnd()); times.add(pts);
        }
        assertTrue(times.stream().anyMatch(pts -> pts > 6 && pts < 10));
        double previous = -1;
        for (String line : request.getJSONArray("text").toJavaList(String.class)) {
            if (!line.startsWith("图片编号=")) { continue; }
            double pts = Double.parseDouble(line.substring(line.indexOf(",PTS=") + 5));
            assertTrue(pts >= previous); previous = pts;
        }
    }

    @Test(expected = IOException.class) public void incompleteSceneOcrCannotSilentlyBecomeAnApprovedTitle() throws Exception {
        StreamDetectClient unavailable = mock(StreamDetectClient.class);
        when(unavailable.recognizeBatch(anyList(), anyList())).thenReturn(Collections.emptyList());
        set(writer, "streamDetectClient", unavailable);
        writer.write(context(), Collections.singletonList(clip("lead.mp4", 9)), work);
    }

    @Test public void modelCannotPromoteUnverifiedKillStatisticsIntoAComboHeadline() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"操作拿下三杀！\",\"focusId\":\"lead/action-001\"}"));
        HighlightHeadlineWriter.Headline result = writer.write(context(), Collections.singletonList(clip("lead.mp4", 9)), work);
        assertEquals(HighlightHeadlineWriter.Origin.CLIP_FACTS, result.getOrigin());
        assertEquals(context().title("精彩操作回放"), result.getTitle()); verify(llm, times(2)).chat(anyList());
    }
    @Test public void comicTitleUsesOriginalEvidenceWithoutEchoingTheReviewersNarrativeOrForcingAKeyword() throws Exception {
        HighlightClipReview template = clip("comic.mp4", 8);
        Decision decision = template.getDecision(); decision.setKind(Kind.COMIC_MOMENT);
        decision.getAction().setType(ActionType.VISUAL_REVERSAL);
        decision.getAction().setDescription("UNTRUSTED_NARRATIVE");
        ComicBasis basis = new ComicBasis(); basis.setRelation(ComicRelation.VISUAL_INCONGRUITY);
        basis.setSetupId("start"); basis.setPayoffId("end"); decision.getAction().setComicBasis(basis);
        HighlightEvidence evidence = new HighlightEvidence(Collections.emptyList(), Collections.emptyList());
        evidence.attachMedia(100, "comic.mp4", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview comic = new HighlightClipReview(template.getSource(), decision, evidence,
                template.getInputIndex(), "context-001");
        assertTrue(comic.isAccepted()); when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"忙活半天，孔位居然反了？\",\"focusId\":\"comic/context-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"visible incongruity\"}"));
        HighlightHeadlineWriter.Headline title = writer.write(context(), Collections.singletonList(comic), work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, title.getOrigin());
        String request = read("headline/draft/request.json").getJSONArray("text").getString(0);
        assertFalse(request.contains("\"verifiedActionCreator\":")); assertFalse(request.contains("UNTRUSTED_NARRATIVE")); assertFalse(request.contains("VISUAL_INCONGRUITY"));
        assertFalse(request.contains("COMIC_MOMENT")); assertFalse(request.contains("\"fallback\""));
        assertEquals(12, read("headline/draft/request.json").getJSONObject("inputIndex").size());
        assertEquals(title.getTitle(), writer.write(context(), Collections.singletonList(comic), work).getTitle());
        verify(llm, times(2)).chat(anyList());
    }

    @Test public void specificCombatHookDoesNotHaveToRepeatTheProtocolKeyword() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"绕到背后，这回真没想到吧？\",\"focusId\":\"lead/action-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"specific visible action\"}"));
        List<HighlightClipReview> selected = Collections.singletonList(clip("lead.mp4", 8));
        HighlightHeadlineWriter.Headline result = writer.write(context(), selected, work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, result.getOrigin()); assertFalse(result.getTitle().contains("操作"));
        assertEquals(result.getTitle(), writer.write(context(), selected, work).getTitle());
        verify(llm, times(2)).chat(anyList());
    }
    @Test public void titleRetainsGameAndPublicCreatorAndIsStableDuringEncodingRetry() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"这波操作，真敢打！\",\"focusId\":\"lead/action-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"focused operation\"}"));
        List<HighlightClipReview> selected = Collections.singletonList(clip("lead.mp4", 9));
        String title = writer.write(context(), selected, work).getTitle();
        assertEquals("英雄联盟｜示例｜这波操作，真敢打！", title);
        HighlightReviewCheckpoint reviews = new HighlightReviewCheckpoint();
        reviews.save(work, "review", selected);
        selected = reviews.load(selected.get(0).getSource(), work, "review").get();
        // 审计中的脱敏允许改变哈希外观，不能成为恢复依据。
        JSONObject audit = read("headline/final.json");
        audit.put("signature", "[redacted-phone]");
        Files.write(new File(work, "headline/final.json").toPath(), JSON.toJSONBytes(audit));
        assertEquals(title, writer.write(context(), selected, work).getTitle());
        Files.delete(new File(work, "headline/final.json").toPath());
        assertEquals(title, writer.write(context(), selected, work).getTitle());
        assertEquals("GENERATED", read("headline/final.json").getString("origin"));
        verify(frames).evidence(any(), anyDouble(), anyDouble(), anyDouble(), any());
        verify(streamDetectClient).recognizeBatch(argThat(images -> images.size() == 1), argThat(names -> names.size() == 1));
        verify(llm, times(2)).chat(argThat(blocks -> blocks.stream().filter(ImageContent.class::isInstance).count() == 1));
        Files.write(selected.get(0).getSource().toPath(), new byte[]{1});
        when(llm.chat(anyList())).thenReturn(response("{candidates:[]}"));
        assertEquals(context().title("精彩操作回放"), writer.write(context(), selected, work).getTitle());
        verify(streamDetectClient, times(2)).recognizeBatch(anyList(), anyList());
    }
    @Test public void groundedColdDraftGetsOneEvidenceBoundRevisionWithItsActualCheckFeedback() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"candidates\":["
                        + "{\"title\":\"连杀三人后转头拆包\",\"focusId\":\"lead/action-001\"},"
                        + "{\"title\":\"操作片段结束\",\"focusId\":\"lead/action-001\"}]}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":false,\"reason\":\"specific fitting reversal is missing\"}"),
                response("{\"title\":\"忙活半天，孔位竟然反了？\",\"focusId\":\"lead/action-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"specific reversal\"}"));
        List<HighlightClipReview> selected = Collections.singletonList(clip("lead.mp4", 9));
        HighlightHeadlineWriter.Headline result = writer.write(context(), selected, work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, result.getOrigin());
        assertTrue(result.getTitle().contains("孔位竟然反了"));
        JSONArray text = read("headline/draft-revision/request.json").getJSONArray("text");
        String feedback = text.getString(text.size() - 1);
        assertTrue(feedback.contains("specific fitting reversal is missing"));
        assertTrue(feedback.contains("人数"));
        assertEquals(result.getTitle(), writer.write(context(), selected, work).getTitle());
        verify(llm, times(4)).chat(anyList());
    }

    @Test public void repeatedClaimRejectedOnRevisionCannotReturnFromTheFirstRoundOrCheckpoint() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        JSONObject draft = response("{title:'无伤操作，全身而退！',focusId:'lead/action-001'}");
        when(llm.chat(anyList())).thenReturn(draft,
                response("{speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['core'],grounded:true,engaging:false,reason:'ordinary action'}"),
                draft, response("{speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['core'],grounded:false,engaging:true,reason:'no survival facts'}"));
        List<HighlightClipReview> selected = Collections.singletonList(clip("lead.mp4", 9));
        assertEquals(HighlightHeadlineWriter.Origin.CLIP_FACTS, writer.write(context(), selected, work).getOrigin());
        assertEquals(context().title("精彩操作回放"), writer.write(context(), selected, work).getTitle());
        assertEquals("CLIP_FACTS", read("headline/checkpoint.json").getString("origin"));
        verify(llm, times(4)).chat(anyList());
    }

    @Before public void setup() throws Exception {
        writer = new HighlightHeadlineWriter(); llm = mock(LlmService.class);
        work = temp.newFolder("work"); image = temp.newFile("frame.jpg");
        ImageIO.write(new BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB), "jpg", image);
        HighlightModelClient model = new HighlightModelClient(); set(model, "llm", llm); set(writer, "model", model);
        frames = mock(FfmpegFrameExtractor.class);
        when(frames.evidence(any(), anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(call -> {
            Constructor<FfmpegFrameExtractor.EvidenceFrame> constructor =
                    FfmpegFrameExtractor.EvidenceFrame.class.getDeclaredConstructor(double.class, File.class);
            constructor.setAccessible(true);
            List<FfmpegFrameExtractor.EvidenceFrame> result = new ArrayList<>();
            double from = call.getArgument(1), to = call.getArgument(2), step = call.getArgument(3);
            for (double pts = from; pts < to - .000001; pts += step) { result.add(constructor.newInstance(pts, image)); }
            return result;
        });
        streamDetectClient = mock(StreamDetectClient.class);
        List<OcrTextDetection> detected = Collections.singletonList(new OcrTextDetection("CURRENT_SCREEN", .99f, Collections.emptyList()));
        when(streamDetectClient.recognizeBatch(anyList(), anyList())).thenAnswer(call ->
                Collections.nCopies(((List<?>) call.getArgument(0)).size(), detected));
        set(writer, "frames", frames); set(writer, "streamDetectClient", streamDetectClient);
    }
    @Test public void headlineWritesOnlyTheLeadingHighlightAndAuditsTheEditorialCheck() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"这波击杀，真敢操作！\",\"focusId\":\"lead/action-001\"}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"uses confirmed result\"}"));
        HighlightHeadlineWriter.Headline headline = writer.write(context(), Arrays.asList(clip("lead.mp4", 9), clip("other.mp4", 8)), work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, headline.getOrigin());
        assertEquals("英雄联盟｜示例｜这波击杀，真敢操作！", headline.getTitle());
        String request = read("headline/draft/request.json").toJSONString();
        assertTrue(request.contains("lead/action-001")); assertFalse(request.contains("other/action-001"));
        String facts = read("headline/draft/request.json").getJSONArray("text").getString(0);
        assertTrue(facts.contains("\"verifiedActionCreator\":\"示例\""));
        assertTrue(facts.contains("\"health\":71"));
        assertTrue(facts.contains("\"health\":12"));
        assertFalse(facts.contains("\"health\":9,"));
        assertTrue(new File(work, "headline/check/validation.json").isFile());
        verify(llm, times(2)).chat(anyList());
    }

    @Test public void validFactRejectionCanRepairOneDraftWithoutRestartingReview() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"无伤操作，全身而退！\",\"focusId\":\"lead/action-001\"}"),
                response("{\"grounded\":false,\"engaging\":true,\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"reason\":\"no survival facts\"}"),
                response("{\"title\":\"绕到背后，这回真没想到吧？\",\"focusId\":\"lead/action-001\"}"),
                response("{\"grounded\":true,\"engaging\":true,\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"reason\":\"visible action\"}"));
        HighlightHeadlineWriter.Headline headline = writer.write(context(), Collections.singletonList(clip("lead.mp4", 9)), work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, headline.getOrigin());
        assertFalse(headline.getTitle().contains("无伤"));
        assertTrue(read("headline/draft-revision/request.json").toJSONString().contains("no survival facts"));
        verify(llm, times(4)).chat(anyList());
    }

    @Test public void repeatedSpeakerClaimCannotPassRevisionOrBlockDelivery() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        HighlightClipReview base = clip("lead.mp4", 9);
        Event hit = GameHighlightRules.event("kill", "self", "part", 10, 9);
        hit.setDeltaKills(2);
        HighlightEvidence evidence = new HighlightEvidence(Collections.singletonList(hit), Collections.emptyList());
        evidence.attachMedia(60, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview lead = new HighlightClipReview(base.getSource(), base.getDecision(), evidence, base.getInputIndex(), "a");
        JSONObject draft = response("{title:'说完安全又拿两次击杀',focusId:'lead/a'}");
        JSONObject check = response("{speechAttribution:'CREATOR_OR_IDENTIFIED_PERSON',evidenceIds:['core'],grounded:true,"
                + "engaging:false,hookType:'RESULT_RESTATEMENT',reason:'cold summary'}");
        when(llm.chat(anyList())).thenReturn(draft, check, draft,
                response("{speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['core'],grounded:true,engaging:true,reason:'reversal'}"));
        assertEquals(context().title("这波拿下2次击杀"), writer.write(context(), Collections.singletonList(lead), work).getTitle());
        verify(llm, times(4)).chat(anyList());
    }

    @Test public void unsupportedSpeechOwnershipIsRejectedEvenWhenTheModelCallsItGrounded() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"刚说装好了，螺丝怎么多了？\",\"focusId\":\"lead/action-001\"}"),
                response("{\"grounded\":true,\"engaging\":true,\"speechAttribution\":\"CREATOR_OR_IDENTIFIED_PERSON\",\"evidenceIds\":[\"core\"],\"reason\":\"speaker identity is missing\"}"),
                response("{\"title\":\"孔位反了，忙活半天白装了？\",\"focusId\":\"lead/action-001\"}"),
                response("{\"grounded\":true,\"engaging\":true,\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"reason\":\"visible reversal\"}"));
        HighlightHeadlineWriter.Headline title = writer.write(context(), Collections.singletonList(clip("lead.mp4", 9)), work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, title.getOrigin());
        assertTrue(title.getTitle().contains("孔位反了"));
        assertFalse(read("headline/check/validation.json").getBooleanValue("sourceValidated"));
        String correction = read("headline/draft-revision/request.json").toJSONString();
        assertTrue(correction.contains("speaker identity is missing"));
        assertFalse(correction.contains("rankedTitleIds"));
        assertFalse(correction.contains("刚说装好了"));
        assertTrue(correction.contains("发言人未经确认"));
        verify(llm, times(4)).chat(anyList());
    }

    @Test public void invalidHeadlineEvidenceStopsAtTheProtocolBoundaryWithoutAnotherDraft() throws Exception {
        HighlightClipReview selected = clip("lead.mp4", 9);
        for (String refs : Arrays.asList("[]", "[\"other/core\"]", "[\"speech-002\"]", "[\"core\",\"core\"]")) {
            work = temp.newFolder(); reset(llm); when(llm.isEnabled()).thenReturn(true);
            when(llm.chat(anyList())).thenReturn(response("{\"title\":\"这个孔位，怎么越装越歪？\",\"focusId\":\"lead/action-001\"}"),
                    response("{\"grounded\":true,\"engaging\":true,\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":" + refs + ",\"reason\":\"source claim\"}"));
            assertEquals(HighlightHeadlineWriter.Origin.REFINEMENT_FAILED,
                    writer.write(context(), Collections.singletonList(selected), work).getOrigin());
            assertFalse(new File(work, "headline/draft-revision/request.json").exists());
            verify(llm, times(2)).chat(anyList());
        }
    }

    @Test public void headlineSpeechAliasResolvesOnlyTheOriginalRetainedUtterance() throws Exception {
        HighlightClipReview original = clip("conversation.mp4", 8);
        HighlightEvidence evidence = new HighlightEvidence(original.getEvidence().getEvents(), Collections.emptyList());
        evidence.attachMedia(100, "fixture", Arrays.asList(
                AsrSegment.builder().startTime(1).endTime(3).text("OUTSIDE").build(),
                AsrSegment.builder().startTime(7).endTime(9).text("孔位怎么是反的").build()), Collections.emptyList());
        HighlightClipReview scoped = new HighlightClipReview(original.getSource(), original.getDecision(), evidence,
                original.getInputIndex(), "action-001");
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{title:'钻头把孔位打歪了',focusId:'conversation/action-001'}"),
                response("{grounded:true,engaging:true,speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['speech-001'],reason:'operation'}"),
                response("{title:'孔位怎么是反的？',focusId:'conversation/action-001'}"),
                response("{grounded:true,engaging:true,hookType:'INTERACTION',speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['speech-001'],reason:'original utterance'}"));
        assertEquals(context().title("孔位怎么是反的？"), writer.write(context(), Collections.singletonList(scoped), work).getTitle());
        assertFalse(read("headline/check/validation.json").getBooleanValue("sourceValidated"));
        JSONObject index = read("headline/speech-index.json"); assertEquals(1, index.size());
        assertEquals(evidence.getSpeechEvidence().get(1).getId(), index.getJSONObject("speech-001").getString("id"));
        assertFalse(read("headline/check/request.json").toJSONString().contains("OUTSIDE"));
    }

    @Test public void headlineDependencyFailureAndWrongFocusHaveExplicitOriginsAndBoundedCalls() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenThrow(new IllegalStateException("Model unavailable"));
        List<HighlightClipReview> selected = Collections.singletonList(clip("lead.mp4", 9));
        assertEquals(HighlightHeadlineWriter.Origin.REFINEMENT_FAILED, writer.write(context(), selected, work).getOrigin());
        verify(llm, times(1)).chat(anyList());
        work = temp.newFolder("wrong-focus"); reset(llm); when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"击杀到手！\",\"focusId\":\"wrong/action-001\"}"));
        assertEquals(HighlightHeadlineWriter.Origin.REFINEMENT_FAILED, writer.write(context(), selected, work).getOrigin());
        assertEquals("headline_refinement_failed", read("headline/validation.json").getString("state"));
        verify(llm, times(1)).chat(anyList());
    }

    @Test public void batchComparisonSkipsUnsupportedSpeechOwnershipAndChoosesTheBestValidDraft() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"candidates\":["
                        + "{\"title\":\"他刚说稳赢，结果呢？\",\"focusId\":\"lead/action-001\"},"
                        + "{\"title\":\"绕到背后，这回真没想到吧？\",\"focusId\":\"lead/action-001\"},"
                        + "{\"title\":\"这个位置，他还真敢绕！\",\"focusId\":\"lead/action-001\"}]}"),
                response("{\"assessments\":["
                        + "{\"titleId\":\"title-01\",\"hookType\":\"INTERACTION\",\"grounded\":true,\"engaging\":true,\"speechAttribution\":\"CREATOR_OR_IDENTIFIED_PERSON\",\"evidenceIds\":[\"core\"],\"reason\":\"unidentified speaker\"},"
                        + "{\"titleId\":\"title-02\",\"hookType\":\"REVERSAL\",\"grounded\":true,\"engaging\":true,\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"reason\":\"visible flank\"},"
                        + "{\"titleId\":\"title-03\",\"hookType\":\"OPERATION_DETAIL\",\"grounded\":true,\"engaging\":true,\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"reason\":\"verified action owner\"}],"
                        + "\"rankedTitleIds\":[\"title-01\",\"title-03\",\"title-02\"]}"));
        HighlightHeadlineWriter.Headline title = writer.write(context(), Collections.singletonList(clip("lead.mp4", 9)), work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, title.getOrigin());
        assertTrue(title.getTitle().endsWith("这个位置，他还真敢绕！"));
        JSONArray checks = read("headline/check/validation.json").getJSONArray("assessments");
        assertFalse(checks.getJSONObject(0).getBooleanValue("sourceValidated"));
        assertTrue(checks.getJSONObject(2).getBooleanValue("sourceValidated"));
        verify(llm, times(2)).chat(anyList());
    }

    @Test public void missingDuplicateAndForeignBatchReferencesFailWithoutUsingAPartiallyCheckedTitle() throws Exception {
        String valid = "{\"titleId\":\"title-01\",\"hookType\":\"OPERATION_DETAIL\",\"grounded\":true,\"engaging\":true,"
                + "\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"reason\":\"visible flank\"}";
        List<String> invalid = Arrays.asList(
                "{\"assessments\":[],\"rankedTitleIds\":[\"title-01\"]}",
                "{\"assessments\":[" + valid + "," + valid + "],\"rankedTitleIds\":[\"title-01\"]}",
                "{\"assessments\":[" + valid.replace("title-01", "foreign") + "],\"rankedTitleIds\":[]}",
                "{\"assessments\":[" + valid + "],\"rankedTitleIds\":[\"foreign\"]}",
                "{\"assessments\":[" + valid + "],\"rankedTitleIds\":[\"title-01\",\"title-01\"]}");
        HighlightClipReview selected = clip("lead.mp4", 9);
        for (String check : invalid) {
            work = temp.newFolder(); reset(llm); when(llm.isEnabled()).thenReturn(true);
            when(llm.chat(anyList())).thenReturn(response("{\"title\":\"绕到背后，这回真没想到吧？\",\"focusId\":\"lead/action-001\"}"), response(check));
            assertEquals(HighlightHeadlineWriter.Origin.REFINEMENT_FAILED,
                    writer.write(context(), Collections.singletonList(selected), work).getOrigin());
            assertFalse(new File(work, "headline/draft-revision/request.json").exists());
            verify(llm, times(2)).chat(anyList());
        }
    }

    @Test public void verifiedFirstDraftSurvivesUnsafeRevisionButEmptyHooksDoNot() throws Exception {
        HighlightClipReview selected = clip("lead.mp4", 9);
        for (String hook : Arrays.asList("RESULT_RESTATEMENT", "REDUNDANT_PHRASE", "NONE")) {
            work = temp.newFolder(); reset(llm); when(llm.isEnabled()).thenReturn(true);
            JSONObject draft = response("{title:'绕到后面才看清孔位',focusId:'lead/action-001'}");
            JSONObject check = response("{grounded:true,engaging:false,hookType:'" + hook + "',"
                    + "speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['core'],reason:'plain result'}");
            when(llm.chat(anyList())).thenReturn(draft, check, response("{title:'对手血量还很健康',focusId:'lead/action-001'}"));
            String body = "RESULT_RESTATEMENT".equals(hook) ? "绕到后面才看清孔位" : "精彩操作回放";
            assertEquals(context().title(body), writer.write(context(), Collections.singletonList(selected), work).getTitle());
            verify(llm, times(3)).chat(anyList());
        }
    }

    @Test public void anUnknownHookIsAProtocolFailureRatherThanAnEditorialRejection() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"这个位置，他还真敢绕！\",\"focusId\":\"lead/action-001\"}"),
                response("{\"grounded\":true,\"engaging\":true,\"hookType\":\"INVENTED_TYPE\","
                        + "\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"reason\":\"unknown hook\"}"));
        assertEquals(HighlightHeadlineWriter.Origin.REFINEMENT_FAILED,
                writer.write(context(), Collections.singletonList(clip("lead.mp4", 9)), work).getOrigin());
        verify(llm, times(2)).chat(anyList());
    }

    private HighlightClipReview clip(String name, double score) throws Exception {
        return source(temp.newFile(name), image, score);
    }

    static HighlightClipReview source(File video, File image, double score) throws IOException {
        String name = video.getName();
        Event event = GameHighlightRules.event("assembly", "self", "part", 10, 9);
        HighlightEvidence evidence = new HighlightEvidence(Collections.singletonList(event), Collections.emptyList(), Arrays.asList(
                new LifeObservation(0, 9, 100, null, LifeState.ALIVE),
                new LifeObservation(6, 71, 100, null, LifeState.ALIVE),
                new LifeObservation(13, 12, 100, null, LifeState.ALIVE)));
        evidence.attachMedia(100, name, Collections.emptyList(), Collections.emptyList());
        Map<String, ImageEvidence> images = new LinkedHashMap<>();
        String digest = image.isFile() ? HighlightModelClient.imageDigest(Files.readAllBytes(image.toPath())) : "digest";
        images.put("start", new ImageEvidence(6, image.toString(), digest));
        images.put("core", new ImageEvidence(10, image.toString(), digest));
        images.put("end", new ImageEvidence(13, image.toString(), digest));
        Decision d = new Decision(); d.setOutcome("highlight"); d.setScore(score);
        d.setActor("self"); d.setKind(Kind.MECHANICAL_OUTPLAY); d.setReason("visible operation");
        d.setStartEvidenceId("start"); d.setCoreEvidenceId("core"); d.setEndEvidenceId("end");
        d.setEvidenceIds(Arrays.asList("start","core","end"));
        LifeCheck core = new LifeCheck(); core.setEvidenceId("core"); core.setState("unknown");
        LifeCheck end = new LifeCheck(); end.setEvidenceId("end"); end.setState("unknown"); d.setLifeStates(Arrays.asList(core,end));
        Action action = new Action(); action.setType(ActionType.POSITIONING); action.setDescription("Visible position adjustment");
        action.setEvidenceIds(d.getEvidenceIds()); d.setAction(action);
        return new HighlightClipReview(video, d, evidence, images, "action-001");
    }
    private HighlightContentContext context() { return new HighlightContentContext(HighlightGame.LOL, "示例"); }
    private JSONObject response(String value) {
        JSONObject payload = JSON.parseObject(value);
        if (payload.containsKey("title")) {
            JSONObject batch = new JSONObject(); batch.put("candidates", Collections.singletonList(payload)); payload = batch;
        } else if (payload.containsKey("grounded")) {
            payload.put("titleId", "title-01");
            if (!payload.containsKey("hookType")) { payload.put("hookType", "OPERATION_DETAIL"); }
            JSONObject batch = new JSONObject(); batch.put("assessments", Collections.singletonList(payload));
            batch.put("rankedTitleIds", Collections.singletonList("title-01")); payload = batch;
        }
        JSONObject reply = new JSONObject(); reply.put("finishReason", "STOP"); reply.put("finalResponse", payload.toJSONString()); return reply;
    }
    private JSONObject read(String name) throws Exception { return JSON.parseObject(new String(Files.readAllBytes(new File(work,name).toPath()), StandardCharsets.UTF_8)); }
    private void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field); f.setAccessible(true); f.set(target,value);
    }

    /** 抽帧间隔和某一帧的血条读数不能用作精确耗时或结局血量。 */
    @Test public void snapshotNumbersCannotBecomeElapsedTimeOrRemainingHealth() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"candidates\":["
                + "{\"title\":\"拿下击杀后一秒被终结\",\"focusId\":\"lead/action-001\"},"
                + "{\"title\":\"被终结时血量只剩71\",\"focusId\":\"lead/action-001\"},"
                + "{\"title\":\"只剩十二血还敢回头？\",\"focusId\":\"lead/action-001\"}]}"),
                response("{candidates:[{title:'血量只剩十二还敢回头？',focusId:'lead/action-001'},"
                        + "{title:'残血还往回打，怎么敢的？',focusId:'lead/action-001'}]}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"end\"],"
                        + "\"grounded\":true,\"engaging\":true,\"reason\":\"visible action\"}"));
        HighlightHeadlineWriter.Headline result = writer.write(context(), Collections.singletonList(clip("lead.mp4", 8)), work);
        assertEquals("英雄联盟｜示例｜残血还往回打，怎么敢的？", result.getTitle());
        JSONArray revision = read("headline/draft-revision/request.json").getJSONArray("text");
        assertTrue(revision.getString(revision.size() - 1).contains("不要写任何数字"));
        assertFalse(new File(work, "headline/check/request.json").exists());
        verify(llm, times(3)).chat(anyList());
    }

    /** 同一句触发多项本地否决时，唯一一次修订要同时知道哪些说法不能再用。 */
    @Test public void missingHealthAndActorEvidenceReachTheSameRevision() throws Exception {
        HighlightClipReview original = clip("lead.mp4", 8);
        HighlightEvidence evidence = new HighlightEvidence(original.getEvidence().getEvents(), Collections.emptyList(),
                Collections.singletonList(new LifeObservation(10, 56, 100, null, LifeState.ALIVE)));
        evidence.attachMedia(100, "lead.mp4", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview lead = new HighlightClipReview(original.getSource(), original.getDecision(), evidence,
                original.getInputIndex(), original.getActionDirectory());
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"title\":\"残血连杀三人后稳稳拆包\",\"focusId\":\"lead/action-001\"}"),
                response("{\"title\":\"残血也能拆包？\",\"focusId\":\"lead/action-001\"}"));
        assertEquals(HighlightHeadlineWriter.Origin.CLIP_FACTS, writer.write(context(), Collections.singletonList(lead), work).getOrigin());
        JSONArray text = read("headline/draft-revision/request.json").getJSONArray("text");
        String feedback = text.getString(text.size() - 1);
        assertTrue(feedback.contains("残血"));
        assertTrue(feedback.contains("拆包"));
        assertTrue(feedback.contains("人数"));
        verify(llm, times(2)).chat(anyList());
    }

    @Test public void unsupportedComboDoesNotDiscardOtherDraftsOrEnterTheEditorialCheck() throws Exception {
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{\"candidates\":["
                        + "{\"title\":\"一套三杀\",\"focusId\":\"lead/action-001\"},"
                        + "{\"title\":\"绕到背后，这回真没想到吧？\",\"focusId\":\"lead/action-001\"}]}"),
                response("{\"speechAttribution\":\"NONE_OR_UNSPECIFIED\",\"evidenceIds\":[\"core\"],\"grounded\":true,\"engaging\":true,\"reason\":\"visible action\"}"));
        HighlightHeadlineWriter.Headline result = writer.write(context(), Collections.singletonList(clip("lead.mp4", 8)), work);
        assertEquals(HighlightHeadlineWriter.Origin.GENERATED, result.getOrigin());
        assertTrue(result.getTitle().endsWith("绕到背后，这回真没想到吧？"));
        assertFalse(read("headline/check/request.json").getString("text").contains("一套三杀"));
    }

    /** 有弹幕看点时仍须审核原始画面，缓存不能替换事实。 */
    @Test public void audienceCannotInventComboOrChangeTitle() throws Exception {
        HighlightClipReview base = clip("audience.mp4", 8);
        Event hit = GameHighlightRules.event("kill", "self", "part", 10, 9);
        Event banner = GameHighlightRules.event("combo_notice", "unknown", "双杀", 10, 10);
        banner.setComboSize(2);
        List<ChatLine> chat = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ChatLine line = new ChatLine(); line.setSecond(17 + i); line.setText("8888"); chat.add(line);
        }
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(hit, banner), Collections.emptyList());
        evidence.attachMedia(60, "fixture", Collections.emptyList(), chat);
        HighlightFocus.observeReactions(evidence);
        assertNull(banner.getAudienceReaction());
        hit.setDeltaKills(2);
        HighlightFocus.observeReactions(evidence);
        Decision d = base.getDecision(); d.setKind(Kind.MULTI_KILL); d.setComboEvidenceId("core");
        d.getAction().setType(ActionType.CHAIN_KILLS);
        HighlightClipReview review = new HighlightClipReview(base.getSource(), d, evidence, base.getInputIndex(), "a");
        assertTrue(review.getValidationIssue(), review.isAccepted());
        assertNotNull(review.getFocus());
        assertTrue(review.getEnd() < 17);
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{title:'双杀之后，弹幕在刷什么？',focusId:'audience/a'}"),
                response("{grounded:true,engaging:true,speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['core'],reason:'verified'}"),
                response("{candidates:[]}"));
        List<HighlightClipReview> selected = Collections.singletonList(review);
        String title = writer.write(context(), selected, work).getTitle();
        assertEquals(context().title("双杀之后，弹幕在刷什么？"), title);
        assertEquals(title, writer.write(context(), selected, work).getTitle());
        verify(llm, times(2)).chat(anyList());
        assertTrue(new File(work, "headline/check/validation.json").isFile());
        JSONObject checkpoint = read("headline/checkpoint.json");
        checkpoint.put("title", context().title("转头偷塔又赢一局"));
        Files.write(new File(work, "headline/checkpoint.json").toPath(), checkpoint.toJSONString().getBytes(StandardCharsets.UTF_8));
        assertEquals(context().title("这波拿下双杀"), writer.write(context(), selected, work).getTitle());
        for (int i = 0; i < 4; i++) { chat.get(i).setSecond(i); }
        HighlightFocus.observeReactions(evidence);
        assertNull(banner.getAudienceReaction());
    }

    /** 只认本人拆包当时的血量与本回合结果，片尾和下一局不能替代生存证据。 */
    @Test public void lowHealthObjectiveRequiresLiveActionAndConfirmedResult() throws Exception {
        HighlightClipReview base = clip("objective.mp4", 9);
        Decision decision = base.getDecision();
        decision.setKind(Kind.LOW_HEALTH_OUTPLAY);
        Event start = GameHighlightRules.event("defusing", "self", "spike", 10, 9);
        Event outcome = GameHighlightRules.event("round_result", "round", "spike", 13, 12);
        outcome.setOutcome(true);
        outcome.setText("获胜");
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(start, outcome), Collections.emptyList(), Arrays.asList(
                new LifeObservation(10, 16, 100, null, LifeState.ALIVE),
                new LifeObservation(13, 11, 100, null, LifeState.ALIVE),
                new LifeObservation(14, 100, 100, null, LifeState.UNKNOWN)));
        evidence.attachMedia(20, "fixture", Collections.emptyList(), Collections.emptyList());
        HighlightClipReview accepted = new HighlightClipReview(base.getSource(), decision, evidence, base.getInputIndex(), "a");
        assertTrue(accepted.getValidationIssue(), accepted.isAccepted());
        assertNotNull(accepted.getFocus());
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{title:'残血还要回去拆包？',focusId:'objective/a'}"),
                response("{grounded:true,engaging:true,speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['core'],reason:'verified'}"));
        HighlightContentContext context = new HighlightContentContext(HighlightGame.VALORANT, "测试");
        assertNotNull(writer.write(context, Collections.singletonList(accepted), work).getTitle());
        outcome.setText("失败");
        assertNull(new HighlightClipReview(base.getSource(), decision, evidence, base.getInputIndex(), "a").getFocus());
        HighlightEvidence stale = evidence.withLifeObservations(Arrays.asList(
                new LifeObservation(10, 16, 100, null, LifeState.ALIVE),
                new LifeObservation(13, 11, 100, null, LifeState.UNKNOWN),
                new LifeObservation(14, 100, 100, null, LifeState.ALIVE)));
        assertFalse(new HighlightClipReview(base.getSource(), decision, stale, base.getInputIndex(), "a").isAccepted());
    }

    /** 纯对白只检查原句，不为标题重新看画面或选择未引用的旁白。 */
    @Test public void dialogueCitesPayoffWithoutImages() throws Exception {
        HighlightClipReview base = clip("speech-only.mp4", 9);
        HighlightEvidence evidence = base.getEvidence();
        evidence.attachMedia(60, "fixture", Arrays.asList(
                AsrSegment.builder().startTime(6).endTime(8).text("说好不熬夜").build(),
                AsrSegment.builder().startTime(8).endTime(9).text("无关广告").build(),
                AsrSegment.builder().startTime(9).endTime(12).text("早上了算早起").build()), Collections.emptyList());
        Decision d = base.getDecision(); d.setActor("unknown"); d.setKind(Kind.COMIC_MOMENT);
        ComicBasis basis = new ComicBasis(); basis.setRelation(ComicRelation.DIALOGUE_EXCHANGE);
        basis.setSetupId(evidence.getSpeechEvidence().get(0).getId()); basis.setPayoffId(evidence.getSpeechEvidence().get(2).getId());
        d.getAction().setType(ActionType.DIALOGUE_PAYOFF); d.getAction().setComicBasis(basis);
        d.getAction().setSpeechEvidenceIds(Arrays.asList(basis.getSetupId(), basis.getPayoffId()));
        HighlightClipReview review = new HighlightClipReview(base.getSource(), d, evidence, base.getInputIndex(), "a");
        when(llm.isEnabled()).thenReturn(true);
        when(llm.chat(anyList())).thenReturn(response("{title:'说好的不熬夜，怎么就算早起了？',focusId:'speech-only/a'}"),
                response("{grounded:true,engaging:true,hookType:'INTERACTION',speechAttribution:'NONE_OR_UNSPECIFIED',evidenceIds:['speech-001','speech-002'],reason:'source'}"));
        assertEquals(context().title("说好的不熬夜，怎么就算早起了？"), writer.write(context(), Collections.singletonList(review), work).getTitle());
        JSONObject input = read("headline/draft/request.json");
        assertTrue(input.getJSONObject("inputIndex").isEmpty());
        assertFalse(input.toJSONString().contains("无关广告"));
        assertTrue(input.getString("text").contains("speech-002"));
    }
}
