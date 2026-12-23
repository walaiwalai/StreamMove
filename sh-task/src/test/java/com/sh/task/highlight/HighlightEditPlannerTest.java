package com.sh.task.highlight;

import com.sh.task.model.HighlightContentContext;
import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightEvidence;
import com.alibaba.fastjson.*;
import com.sh.common.delivery.HighlightGame;
import com.sh.task.service.LlmService;
import com.sh.task.model.HighlightClipReview.*;
import com.sh.task.model.HighlightEvidence.*;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class HighlightEditPlannerTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    private HighlightEditPlanner planner;
    private HighlightModelClient model;
    private HighlightClipReview source;
    private File work;

    @Before public void setup() throws Exception {
        planner = new HighlightEditPlanner(); model = mock(HighlightModelClient.class);
        set(planner, "model", model);
        set(planner, "checkpoint", new HighlightReviewCheckpoint());
        work = temp.newFolder("work"); File video = temp.newFile("source.mp4");
        Files.write(video.toPath(), new byte[]{1, 2, 3});
        Map<String, ImageEvidence> images = new LinkedHashMap<>();
        int time = 0;
        for (String id : Arrays.asList("start", "core", "end")) {
            File image = temp.newFile(id + ".jpg"); Files.write(image.toPath(), new byte[]{4, 5, 6});
            String digest = Base64.getEncoder().encodeToString(DigestUtils.sha256(Files.readAllBytes(image.toPath())));
            images.put(id, new ImageEvidence(time, image.getPath(), digest)); time += 12;
        }
        images.put("idle1", new ImageEvidence(15, images.get("core").getImage(), images.get("core").getSha256()));
        images.put("idle2", new ImageEvidence(21, images.get("end").getImage(), images.get("end").getSha256()));
        Event event = GameHighlightRules.event("kill", "self", "target", 12, 11); event.setDeltaKills(2);
        HighlightEvidence evidence = new HighlightEvidence(Collections.singletonList(event), Collections.emptyList());
        evidence.attachMedia(40, video.getName(), Collections.emptyList(), Collections.emptyList());
        Decision decision = new Decision(); decision.setOutcome("highlight"); decision.setScore(8d);
        decision.setKind(Kind.MULTI_KILL); decision.setActor("self"); decision.setReason("Source facts");
        decision.setStartEvidenceId("start"); decision.setCoreEvidenceId("core"); decision.setEndEvidenceId("end");
        decision.setEvidenceIds(Arrays.asList("start", "core", "end"));
        LifeCheck core = new LifeCheck(); core.setEvidenceId("core"); core.setState("unknown");
        LifeCheck end = new LifeCheck(); end.setEvidenceId("end"); end.setState("unknown");
        decision.setLifeStates(Arrays.asList(core, end));
        Action action = new Action(); action.setType(ActionType.CHAIN_KILLS); action.setDescription("Visible source process");
        action.setEvidenceIds(decision.getEvidenceIds()); decision.setAction(action);
        source = new HighlightClipReview(video, decision, evidence, images, "action-001"); assertTrue(source.isAccepted());
    }

    @Test public void validatedJumpCutsResumeFromTheSameCheckpointAndKeepPlaybackMidpoint() throws Exception {
        when(model.request(anyList(), anyMap(), any(), eq("visual_edit_plan"), anyString())).thenReturn(
                JSON.parseObject("{removeGapIds:['gap-2']}"));
        HighlightClipReview edited = planner.refine(source, work, context());
        assertEquals(2, edited.getOutputIntervals().size()); assertEquals(16, edited.getOutputDuration(), 0);
        HighlightClipReview resumed = planner.refine(source, work, context());
        assertEquals(edited.getOutputDuration(), resumed.getOutputDuration(), 0);
        assertEquals(edited.getOutputIntervals().size(), resumed.getOutputIntervals().size());
        verify(model, times(1)).request(anyList(), anyMap(), any(), anyString(), anyString());
    }

    @Test public void modelAuditMetadataStaysOutOfTheEditPlan() throws Exception {
        LlmService llm = mock(LlmService.class);
        JSONObject response = new JSONObject();
        response.put("finishReason", "STOP");
        response.put("requestedModel", "vision");
        response.put("finalResponse", "{\"removeGapIds\":[\"gap-2\"]}");
        when(llm.chat(anyList())).thenReturn(response);
        HighlightModelClient client = new HighlightModelClient();
        set(client, "llm", llm);
        set(planner, "model", client);
        assertEquals(2, planner.refine(source, work, context()).getOutputIntervals().size());
        File audit = new File(work, "edit-plan/" + source.getClipId() + "/response.json");
        assertEquals("vision", JSON.parseObject(new String(Files.readAllBytes(audit.toPath()), StandardCharsets.UTF_8)).getString("requestedModel"));
    }

    @Test public void unknownGapIsNotConvertedIntoAnEmptyOrCompletedPlan() throws Exception {
        when(model.request(anyList(), anyMap(), any(), anyString(), anyString())).thenReturn(
                JSON.parseObject("{removeGapIds:['other-candidate']}"));
        try { planner.refine(source, work, context()); fail("Unknown image accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("gap reference")); }
        assertFalse(new File(work, "edit-plan/" + source.getClipId() + "/checkpoint.json").exists());

    }

    @Test public void repeatedSourceAliasDoesNotPermitReusingDifferentMedia() throws Exception {
        when(model.request(anyList(), anyMap(), any(), anyString(), anyString())).thenReturn(
                JSON.parseObject("{removeGapIds:[]}"));
        planner.refine(source, work, context());
        Files.write(source.getSource().toPath(), new byte[]{9, 8, 7});
        planner.refine(source, work, context());
        verify(model, times(2)).request(anyList(), anyMap(), any(), anyString(), anyString());
    }

    @Test public void combatPaddingCannotBringBackSpectatorFramesOrAbortTheBatch() throws Exception {
        Map<String, ImageEvidence> images = new LinkedHashMap<>(source.getInputIndex());
        ImageEvidence first = images.get("start");
        images.put("start", new ImageEvidence(9, first.getImage(), first.getSha256()));
        HighlightEvidence evidence = new HighlightEvidence(source.getEvidence().getEvents(),
                Arrays.asList(new BlockedInterval(0, 9), new BlockedInterval(25, 29)),
                Arrays.asList(new LifeObservation(10, 100, 100, null, LifeState.ALIVE),
                        new LifeObservation(12, 30, 100, null, LifeState.ALIVE)));
        evidence.attachMedia(40, source.getSource().getName(), Collections.emptyList(), Collections.emptyList());
        HighlightClipReview combat = new HighlightClipReview(source.getSource(), source.getDecision(), evidence, images, "action-001");
        assertTrue(combat.isAccepted());
        when(model.request(anyList(), anyMap(), any(), anyString(), anyString())).thenReturn(
                JSON.parseObject("{removeGapIds:['gap-1']}"));
        for (int attempt = 0; attempt < 2; attempt++) {
            HighlightClipReview edited = planner.refine(combat, work, context());
            assertEquals(9, edited.getStart(), 0);
            assertEquals(25, edited.getEnd(), 0);
            assertEquals(2, edited.getOutputIntervals().size());
        }
        verify(model).request(anyList(), anyMap(), any(), anyString(), anyString());
    }

    private HighlightContentContext context() { return new HighlightContentContext(HighlightGame.LOL, "creator"); }
    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }
}
