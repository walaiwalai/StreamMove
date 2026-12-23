package com.sh.task.highlight;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.common.delivery.HighlightGame;
import com.sh.common.media.MediaCmd;
import com.sh.task.model.AsrSegment;
import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightContentContext;
import com.sh.task.model.HighlightEvidence;
import com.sh.task.model.HighlightMask;
import com.sh.task.model.HighlightMaskPlan;
import com.sh.task.model.VideoInterval;
import com.sh.task.service.LlmService;
import dev.langchain4j.data.message.ImageContent;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.Buffer;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class HighlightCoverSelectorTest {
    private static final String CHOICE = "{\"gameFrame\":\"cover-frame-00003\",\"focus\":[500,450],"
            + "\"webcamFrame\":\"cover-frame-00006\",\"webcam\":[700,700,1000,1000],\"lines\":[\"孔位反了\",\"难怪装不进\"]}";
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    private final HighlightCoverSelector selector = new HighlightCoverSelector();
    private final AppleVisionClient vision = new AppleVisionClient();
    private final LlmService llm = mock(LlmService.class);
    private final HighlightContentContext context = new HighlightContentContext(HighlightGame.VALORANT, "示例");
    private final String title = context.title("孔位反了难怪装不进");
    private HighlightClipReview lead;
    private File work;

    @Before public void prepare() throws Exception {
        HighlightModelClient client = new HighlightModelClient();
        setField(client, "llm", llm);
        setField(selector, "model", client);
        setField(selector, "frames", new FfmpegFrameExtractor());
        setField(selector, "vision", vision);
        work = temp.newFolder("scene");
        File source = new File(work, "test action.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=c=blue:s=320x180:r=20:d=15,drawbox=x=224:y=126:w=96:h=54:color=lime:t=fill:enable='gte(t,10.4)',"
                        + "drawbox=x=20:y=60:w=10:h=25:color=red:t=fill:enable='lt(t,9.8)'",
                "-f", "lavfi", "-i", "sine=duration=15", "-c:v", "libx264", "-preset", "ultrafast", source.toString());
        lead = HighlightHeadlineWriterTest.source(source, source, 9);
    }

    @Test public void selectedGameAndSeparateCameraReachFirstFrameOnlyAndRetryReusesSelection() throws Exception {
        when(llm.chat(anyList())).thenReturn(response(CHOICE));
        HighlightCover cover = selector.select(lead, context, title, HighlightMaskPlan.empty(), work);
        assertTrue(cover.hasFrame());
        assertEquals(Arrays.asList("无畏契约｜示例", "孔位反了", "难怪装不进"), cover.getLines());
        JSONObject index = audit("request").getJSONObject("inputIndex");
        assertEquals(6, index.size());
        assertEquals(9.5, index.getJSONObject("cover-frame-00003").getDoubleValue("pts"), .01);
        assertTrue(selector.select(lead, context, title, HighlightMaskPlan.empty(), work).hasFrame());
        verify(llm).chat(anyList());
        File video = new File(work, "result.mp4");
        assertTrue(new HighlightVideoRenderer().mergeWithCover(lead.getOutputIntervals(), video, cover, HighlightMaskPlan.empty(), context.getGame()));
        HighlightVideoRenderer.validateClip(video, HighlightVideoRenderer.highlightDuration(lead.getOutputIntervals()));
        for (String time : Arrays.asList("0", "1.2")) {
            File frame = new File(work, time + ".png");
            MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-ss", time, "-i", video.toString(), "-frames:v", "1", frame.toString());
            BufferedImage extracted = ImageIO.read(frame);
            Color corner = new Color(extracted.getRGB(290, 160));
            assertTrue("0".equals(time) ? corner.getGreen() > 200 : corner.getBlue() > 200);
            assertTrue(new Color(extracted.getRGB(130, 115)).getBlue() > 200);
        }
        BufferedImage portrait = cover.render(540, 960);
        assertTrue(new Color(portrait.getRGB(500, 900)).getGreen() > 200);
        assertTrue(new Color(portrait.getRGB(270, 540)).getBlue() > 200);
    }

    @Test public void personMaskKeepsOnlyForegroundAndFailureRetainsSelectionOnRetry() throws Exception {
        when(llm.chat(anyList())).thenReturn(response(CHOICE));
        try (MockWebServer host = new MockWebServer()) {
            setField(vision, "url", host.url("/person-mask").toString());
            BufferedImage mask = new BufferedImage(88, 54, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < 54; y++) {
                for (int x = 34; x < 65; x++) { mask.setRGB(x, y, Color.WHITE.getRGB()); }
            }
            host.enqueue(png(mask));
            HighlightCover selected = selector.select(lead, context, title, HighlightMaskPlan.empty(), work);
            assertEquals("cutout", audit("validation").getString("camera"));
            BufferedImage crop = ImageIO.read(host.takeRequest().getBody().inputStream());
            assertEquals(88, crop.getWidth());
            assertEquals(54, crop.getHeight());
            assertTrue(new Color(crop.getRGB(40, 30)).getGreen() > 200);
            BufferedImage portrait = selected.render(540, 960);
            assertTrue(new Color(portrait.getRGB(370, 900)).getGreen() > 200);
            assertTrue(new Color(portrait.getRGB(510, 900)).getGreen() < 200);
            assertTrue(new Color(selected.render(640, 360).getRGB(535, 320)).getGreen() > 200);
            host.enqueue(png(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)));
            host.enqueue(png(new BufferedImage(88, 54, BufferedImage.TYPE_INT_RGB)));
            host.enqueue(new MockResponse().setResponseCode(204));
            host.enqueue(new MockResponse().setResponseCode(503));
            for (int i = 0; i < 4; i++) {
                HighlightCover fallback = selector.select(lead, context, title, HighlightMaskPlan.empty(), work);
                assertEquals("inset", audit("validation").getString("camera"));
                assertTrue(new Color(fallback.render(540, 960).getRGB(510, 900)).getGreen() > 200);
                assertEquals(selected.getLines(), fallback.getLines());
            }
            assertEquals(5, host.getRequestCount());
            verify(llm).chat(anyList());
        }
    }

    private MockResponse png(BufferedImage mask) throws IOException {
        Buffer bytes = new Buffer();
        assertTrue(ImageIO.write(mask, "png", bytes.outputStream()));
        return new MockResponse().setHeader("Content-Type", "image/png").setBody(bytes);
    }

    @Test public void leagueCoverOmitsOnlyGamePrefixEvenWhenSelectionFails() throws Exception {
        HighlightContentContext league = new HighlightContentContext(HighlightGame.LOL, "示例");
        when(llm.chat(anyList())).thenReturn(response(CHOICE)).thenThrow(new IOException("offline"));
        HighlightCover selected = selector.select(lead, league, league.title("孔位反了难怪装不进"), HighlightMaskPlan.empty(), work);
        assertEquals(Arrays.asList("示例", "孔位反了", "难怪装不进"), selected.getLines());
        HighlightCover overlay = selector.select(lead, league, league.title("英雄联盟里也能拼模型"), HighlightMaskPlan.empty(), work);
        assertFalse(overlay.hasFrame());
        assertEquals("示例｜英雄联盟里也能拼模型", overlay.getTitle());
        assertEquals("英雄联盟｜示例｜孔位反了难怪装不进", league.title("孔位反了难怪装不进"));
    }

    @Test public void maskAppliesBeforeCameraEnlargementAndInventedWordsAreNeverPainted() throws Exception {
        when(llm.chat(anyList())).thenReturn(response(CHOICE.replace("孔位反了", "编造的场景")));
        HighlightMaskPlan masks = new HighlightMaskPlan(Collections.singletonList(new HighlightMask(.70, .70, .30, .30)));
        HighlightCover cover = selector.select(lead, context, title, masks, work);
        assertTrue(cover.hasFrame());
        assertEquals("孔位反了难怪装不进", cover.getLines().get(1) + cover.getLines().get(2));
        assertEquals(Color.BLACK.getRGB(), cover.render(640, 360).getRGB(580, 320));
        assertTrue(selector.select(lead, context, title, HighlightMaskPlan.empty(), work).hasFrame());
        verify(llm, times(2)).chat(anyList());
    }

    @Test public void usesFinalEligibleKillAndDoesNotInventWebcamOrCrossCutBoundary() throws Exception {
        AppleVisionClient unused = mock(AppleVisionClient.class);
        setField(selector, "vision", unused);
        HighlightEvidence.Event kill = GameHighlightRules.event("gain", "self", "result", 11, 10);
        kill.setDeltaKills(1);
        HighlightEvidence.Event weak = GameHighlightRules.event("uncertain", "self", "result", 12, 11);
        weak.setDeltaKills(1);
        weak.setWeak(true);
        HighlightEvidence evidence = new HighlightEvidence(Arrays.asList(kill, weak), Collections.emptyList());
        evidence.attachMedia(15, lead.getSource().getName(), Collections.emptyList(), Collections.emptyList());
        lead = new HighlightClipReview(lead.getSource(), lead.getDecision(), evidence, lead.getInputIndex(), "operation");
        assertTrue(lead.isAccepted());
        when(llm.chat(anyList())).thenReturn(response("{\"gameFrame\":\"cover-frame-00002\",\"focus\":[500,500],\"webcam\":null}"));
        HighlightCover cover = selector.select(lead, context, title, HighlightMaskPlan.empty(), work);
        assertTrue(cover.hasFrame());
        verify(unused, never()).personMask(any());
        assertEquals("none", audit("validation").getString("camera"));
        BufferedImage portrait = cover.render(540, 960);
        Color corner = new Color(portrait.getRGB(500, 900));
        Color center = new Color(portrait.getRGB(270, 480));
        assertTrue(center.getBlue() > 200 && center.getBlue() > corner.getBlue());
        assertTrue(corner.getBlue() > corner.getGreen() && corner.getBlue() > corner.getRed());
        JSONObject index = audit("request").getJSONObject("inputIndex");
        assertEquals(10, index.getJSONObject("cover-frame-00002").getDoubleValue("pts"), .01);
        VideoInterval cut = new VideoInterval(lead.getSource(), 10.9, 11.5);
        List<FfmpegFrameExtractor.EvidenceFrame> frames = new FfmpegFrameExtractor().coverFrames(cut, 11, temp.newFolder());
        assertEquals(1, frames.size());
        assertEquals(11.2, frames.get(0).getPts(), .01);
    }

    @Test public void coverDoesNotSelectNextDecodedFrameBeyondFractionalCut() throws Exception {
        for (VideoInterval cut : Arrays.asList(new VideoInterval(lead.getSource(), 10.71, 11.185),
                new VideoInterval(lead.getSource(), 10.711, 11.2))) {
            List<FfmpegFrameExtractor.EvidenceFrame> frames = new FfmpegFrameExtractor().coverFrames(cut, 10.97, temp.newFolder());
            assertEquals(1, frames.size());
            assertEquals(10.8, frames.get(0).getPts(), .001);
        }
    }

    @Test public void dialogueCoverFollowsTheRetainedPayoffInsteadOfTheSetup() throws Exception {
        assertEquals(12, dialogueFrame("", 2), .01);
    }

    @Test public void dialogueCoverUsesTheVerifiedReversalFrameWhenPresent() throws Exception {
        assertEquals(9, dialogueFrame(",gameFrameId:'core'", 1), .01);
    }

    private double dialogueFrame(String gameReference, int intervals) throws Exception {
        HighlightEvidence.Event kill = GameHighlightRules.event("gain", "self", "result", 10, 9);
        kill.setDeltaKills(1);
        HighlightEvidence evidence = new HighlightEvidence(Collections.singletonList(kill), Collections.emptyList());
        evidence.attachMedia(15, lead.getSource().getName(), Arrays.asList(
                AsrSegment.builder().startTime(2).endTime(4).text("我就看看").build(),
                AsrSegment.builder().startTime(12).endTime(14).text("怎么看着看着拿了人头").build()), Collections.emptyList());
        HighlightClipReview.Decision decision = new DialogueReviewProtocol(evidence, context).decodeDetail(
                JSON.parseObject("{reviews:[{outcome:'highlight',score:8,contrastKind:'ROLE_REVERSAL',"
                        + "speechEvidenceIds:['line-001','line-002'],setupId:'line-001',payoffId:'line-002'" + gameReference + "}]}"));
        HighlightClipReview dialogue = new HighlightClipReview(lead.getSource(), decision, evidence, lead.getInputIndex(), "speech");
        assertTrue(dialogue.isAccepted());
        assertEquals(intervals, dialogue.getOutputIntervals().size());
        when(llm.chat(anyList())).thenReturn(response("{\"gameFrame\":\"cover-frame-00002\",\"focus\":[500,500]}"));
        assertTrue(selector.select(dialogue, context, context.title("说好只看看呢"), HighlightMaskPlan.empty(), work).hasFrame());
        return audit("request").getJSONObject("inputIndex").getJSONObject("cover-frame-00002").getDoubleValue("pts");
    }

    @Test public void badIdBadGeometryAndUnavailableModelUseApprovedOverlayWithSeparateAuditStates() throws Exception {
        when(llm.chat(anyList())).thenReturn(response(CHOICE.replace("00003", "00007")),
                response(CHOICE.replace("700,700", "1000,700")), response(CHOICE.replace("500,450", "500.5,450")),
                response("{\"gameFrame\":null}"), response("{\"insufficient\":true}")).thenThrow(new IOException("offline"));
        for (String state : Arrays.asList("invalid_selection", "invalid_selection", "invalid_selection", "no_match", "insufficient_evidence", "call_failed")) {
            HighlightCover cover = selector.select(lead, context, title, HighlightMaskPlan.empty(), work);
            assertFalse(cover.hasFrame());
            assertEquals(title, cover.getTitle());
            assertEquals(state, audit("validation").getString("state"));
        }
        verify(llm, times(6)).chat(argThat(blocks -> blocks.stream().anyMatch(ImageContent.class::isInstance)));
    }

    private void setField(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private JSONObject response(String selection) {
        JSONObject response = new JSONObject();
        response.put("finishReason", "STOP");
        response.put("finalResponse", selection);
        return response;
    }

    private JSONObject audit(String file) throws IOException {
        return JSON.parseObject(Files.readAllBytes(new File(work, "cover/" + file + ".json").toPath()), JSONObject.class);
    }
}
