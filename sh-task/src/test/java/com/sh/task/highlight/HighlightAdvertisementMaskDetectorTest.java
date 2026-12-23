package com.sh.task.highlight;

import com.sh.task.model.HighlightMask;
import com.sh.task.model.HighlightMaskPlan;
import com.sh.task.model.InMemoryVideoFrame;
import com.sh.task.model.OcrTextDetection;
import com.sh.task.service.StreamDetectClient;
import com.sh.task.model.VideoInterval;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.List;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class HighlightAdvertisementMaskDetectorTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();
    private HighlightAdvertisementMaskDetector detector;
    private HighlightModelClient model;
    private StreamDetectClient streamDetectClient;
    private File work;

    @Before public void setup() throws Exception {
        work = temporary.newFolder();
        File image = temporary.newFile("frame.png");
        BufferedImage pixels = new BufferedImage(400, 240, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = pixels.createGraphics();
        graphics.setColor(Color.DARK_GRAY); graphics.fillRect(0, 0, 400, 240);
        graphics.setColor(Color.WHITE); graphics.drawRect(15, 135, 125, 75); graphics.dispose();
        assertTrue(ImageIO.write(pixels, "png", image));
        FfmpegFrameExtractor frames = mock(FfmpegFrameExtractor.class);
        when(frames.extract(any(File.class), anyInt(), eq("null")))
                .thenReturn(new InMemoryVideoFrame(0, Files.readAllBytes(image.toPath())));
        detector = new HighlightAdvertisementMaskDetector(); model = mock(HighlightModelClient.class); streamDetectClient = mock(StreamDetectClient.class);
        inject("frameExtractor", frames); inject("streamDetectClient", streamDetectClient); inject("model", model);
        inject("regionResolver", new AdvertisementRegionResolver());
    }

    @Test public void buildsMaskFromTrustedOcrBoundsAndModelIds() throws Exception {
        supply(Arrays.asList(text("fixture keyboard", 28, 155, 72, 15), text("product model", 30, 183, 65, 15)));
        reply("{\"advertisements\":[{\"candidateId\":\"F01-C001\",\"confidence\":0.98},{\"candidateId\":\"F01-C002\",\"confidence\":0.97}]}");
        HighlightMaskPlan plan = detect(Collections.emptySet());
        assertEquals(1, plan.getMasks().size());
        assertTrue(plan.getMasks().get(0).getWidth() > .2);
        assertTrue(plan.getMasks().get(0).getHeight() > .1);
        assertTrue(new File(work, "advertisement-mask/validation.json").isFile());
    }

    @Test public void confirmedIdentityCannotBecomeAdvertisingEvenWithHighModelConfidence() throws Exception {
        supply(Arrays.asList(text("fixture player", 30, 30, 100, 15), text("keyboard offer", 28, 155, 72, 15)));
        reply("{\"advertisements\":[{\"candidateId\":\"F01-C001\",\"confidence\":1},{\"candidateId\":\"F01-C002\",\"confidence\":0.99}]}");
        HighlightMaskPlan plan = detect(Collections.singleton("fixture player"));
        assertEquals(1, plan.getMasks().size());
        for (HighlightMask mask : plan.getMasks()) {
            assertFalse(new Rectangle((int)(mask.getX() * 400), (int)(mask.getY() * 240),
                    (int)(mask.getWidth() * 400), (int)(mask.getHeight() * 240)).intersects(new Rectangle(30, 30, 100, 15)));
        }
    }

    @Test public void advertisingContainingANameDoesNotInheritIdentityProtection() throws Exception {
        supply(Collections.singletonList(text("fixture player keyboard offer", 28, 155, 100, 15)));
        reply("{\"advertisements\":[{\"candidateId\":\"F01-C001\",\"confidence\":0.99}]}");
        assertFalse(detect(Collections.singleton("fixture player")).isEmpty());
    }

    @Test public void malformedModelEvidenceHasAnExplicitFailureAuditAndOptionalMaskFallback() throws Exception {
        supply(Collections.singletonList(text("keyboard offer", 28, 155, 100, 15)));
        for (String row : Arrays.asList("{\"candidateId\":\"unknown\",\"confidence\":1}",
                "{\"candidateId\":\"F01-C001\",\"confidence\":\"1\"}", "{\"candidateId\":\"F01-C001\",\"confidence\":2}")) {
            reply("{\"advertisements\":[" + row + "]}");
            assertTrue(detect(Collections.emptySet()).isEmpty());
            JSONObject audit = JSON.parseObject(new String(Files.readAllBytes(new File(work, "advertisement-mask/validation.json").toPath()),
                    StandardCharsets.UTF_8));
            assertEquals("mask_failed", audit.getString("state"));
        }
    }

    private HighlightMaskPlan detect(Set<String> identities) {
        return detector.detect(Collections.singletonList(new VideoInterval(new File("P01.mp4"), 10, 40)), work, identities);
    }

    private OcrTextDetection text(String value, int x, int y, int width, int height) {
        return new OcrTextDetection(value, .99f, Arrays.asList(x, y, x + width, y, x + width, y + height, x, y + height));
    }

    private void supply(List<OcrTextDetection> rows) {
        when(streamDetectClient.recognizeBatch(anyList(), anyList())).thenReturn(Arrays.asList(rows, rows, rows));
    }

    private void reply(String response) throws Exception {
        when(model.request(anyList(), anyMap(), any(File.class), eq("advertisement_mask"), anyString()))
                .thenReturn(JSON.parseObject(response));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = detector.getClass().getDeclaredField(name); field.setAccessible(true); field.set(detector, value);
    }
}
