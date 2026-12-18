package com.sh.engine.processor.plugin.highlight;

import com.sh.config.exception.StreamerRecordException;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.model.highlight.core.GameFrameDetection.ValorantFrameDetection;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.model.highlight.core.HighlightProcessContext;
import com.sh.engine.service.OcrService;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.stream.Collectors;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class HighlightTimelineProviderTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final OcrService ocr = mock(OcrService.class);
    private final FfmpegFrameExtractor extractor = spy(new FfmpegFrameExtractor());
    private final AtomicIntegerArray attempts = new AtomicIntegerArray(4);
    private final List<Double> times = Arrays.asList(0.0, 8.3, 16.6, 24.9);
    private HighlightProcessContext context;
    private File video;

    @Before public void prepare() throws Exception {
        video = new File(temporary.getRoot(), "P05.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "testsrc2=size=96x64:rate=10:duration=26", "-c:v", "libx264", "-g", "83",
                "-sc_threshold", "0", video.toString());
        context = new HighlightProcessContext(temporary.getRoot().toString(),
                Collections.singletonList(video), temporary.newFolder());
        List<Integer> imagesByTime = new ArrayList<>();
        new FfmpegFrameExtractor().streamKeyFrames(video, 4, "null", 10, frame -> {
            assertEquals(times.get(imagesByTime.size()), frame.getTimestampSeconds(), 0);
            imagesByTime.add(Arrays.hashCode(frame.getJpegData()));
        });
        assertEquals(times.size(), imagesByTime.stream().distinct().count());
        CountDownLatch lastStarted = new CountDownLatch(1);
        when(ocr.detectFrames(eq(HighlightGame.VALORANT), anyList())).thenAnswer(call -> {
            List<byte[]> images = call.getArgument(1);
            int index = imagesByTime.indexOf(Arrays.hashCode(images.get(0)));
            int attempt = attempts.incrementAndGet(index);
            if (index == 3) { lastStarted.countDown(); }
            if (attempt == 1 && index % 2 == 1) {
                assertTrue(lastStarted.await(5, TimeUnit.SECONDS));
                throw new IllegalStateException("OCR unavailable");
            }
            ValorantFrameDetection detection = new ValorantFrameDetection();
            detection.setGame(HighlightGame.VALORANT);
            detection.setWidth(100 + index);
            detection.setHeight(64);
            detection.setKillFeed(Collections.emptyList());
            return Collections.singletonList(detection);
        });
    }

    @Test public void retryFillsOnlyHolesAndPublishesOneSortedTimeline() throws Exception {
        failFirstScan();
        List<Frame> frames = scan();
        assertEquals(times, frames.stream().map(Frame::getPts).collect(Collectors.toList()));
        for (int i = 0; i < frames.size(); i++) {
            assertEquals(100 + i, frames.get(i).getDetection().getWidth());
            assertEquals(i % 2 == 0 ? 1 : 2, attempts.get(i));
        }
        assertEquals(4, scan().size());
        verify(extractor, times(2)).streamKeyFrames(eq(video), anyInt(), anyString(), anyLong(), any());
        verify(ocr, times(6)).detectFrames(any(), anyList());
        assertArrayEquals(new String[]{"P05.mp4.ocr.json"}, context.getWorkDirectory().list());
    }

    @Test public void changedRecordingInvalidatesPartialResults() throws Exception {
        failFirstScan();
        assertTrue(video.setLastModified(video.lastModified() - 10000));
        assertEquals(4, scan().size());
        for (int i = 0; i < times.size(); i++) {
            assertEquals(2, attempts.get(i));
        }
    }

    @Test public void corruptFrameIsRetriedWithoutLosingOtherProgress() throws Exception {
        failFirstScan();
        File partial = new File(context.getWorkDirectory(), "P05.mp4.ocr.partial");
        File[] versions = partial.listFiles();
        assertNotNull(versions);
        assertEquals(1, versions.length);
        Files.write(new File(versions[0], "0.0.json").toPath(), new byte[]{'{'});
        assertEquals(4, scan().size());
        assertEquals(2, attempts.get(0));
        assertEquals(1, attempts.get(2));
    }

    @Test public void extractorFailurePreservesProgressUntilTheNextCompleteScan() throws Exception {
        failFirstScan();
        doThrow(new IllegalStateException("FFmpeg stopped")).doCallRealMethod().when(extractor)
                .streamKeyFrames(eq(video), anyInt(), anyString(), anyLong(), any());
        try {
            scan();
            fail("Failed extraction accepted");
        } catch (IllegalStateException expected) {
            assertEquals("FFmpeg stopped", expected.getMessage());
        }
        assertEquals(4, scan().size());
        assertEquals(1, attempts.get(0));
        assertEquals(1, attempts.get(2));
    }

    private void failFirstScan() throws Exception {
        try {
            scan();
            fail("Incomplete timeline accepted");
        } catch (StreamerRecordException expected) {
            assertEquals("OCR unavailable", expected.getCause().getMessage());
        }
        assertFalse(new File(context.getWorkDirectory(), "P05.mp4.ocr.json").exists());
    }

    private List<Frame> scan() throws Exception {
        HighlightTimelineProvider provider = new HighlightTimelineProvider();
        Field client = HighlightTimelineProvider.class.getDeclaredField("ocrClient");
        client.setAccessible(true);
        client.set(provider, ocr);
        Field stream = HighlightTimelineProvider.class.getDeclaredField("frameStreamExtractor");
        stream.setAccessible(true);
        stream.set(provider, extractor);
        return provider.scan(context, HighlightGame.VALORANT);
    }
}
