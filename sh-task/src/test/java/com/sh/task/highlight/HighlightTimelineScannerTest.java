package com.sh.task.highlight;

import com.sh.common.exception.StreamMoveException;
import com.sh.common.delivery.HighlightGame;
import com.sh.common.media.MediaCmd;
import com.sh.task.model.GameFrameDetection.ValorantFrameDetection;
import com.sh.task.model.GameFrameDetection.LolFrameDetection;
import com.sh.task.model.GameFrameDetection.HealthBar;
import com.sh.task.model.GameFrameDetection.HealthBars;
import com.sh.task.model.HighlightEvidence.Frame;
import com.sh.task.model.HighlightProcessContext;
import com.sh.task.model.InMemoryVideoFrame;
import com.sh.task.service.StreamDetectClient;
import com.sh.task.highlight.analysis.SeiMediaClock;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.stream.Collectors;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class HighlightTimelineScannerTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();
    private final StreamDetectClient streamDetectClient = mock(StreamDetectClient.class);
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
        when(streamDetectClient.detectFrames(eq(HighlightGame.VALORANT), anyList())).thenAnswer(call -> {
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

    @Test public void onlyCompleteNegativeSamplesAcrossEveryPartSkipTheScan() throws Exception {
        File last = temporary.newFile("P06.mp4");
        List<SeiMediaClock.Source> parts = Arrays.asList(new SeiMediaClock.Source(video, 100, 0, Collections.emptyList()),
                new SeiMediaClock.Source(last, 100, 0, Collections.emptyList()));
        HighlightProcessContext input = new HighlightProcessContext(context.getRecordPath(),
                Arrays.asList(video, last), context.getWorkDirectory());
        doAnswer(call -> new InMemoryVideoFrame((int) call.getArgument(1), new byte[]{1}))
                .when(extractor).extract(any(), anyInt(), eq("null"));
        HighlightTimelineScanner scanner = scanner();
        assertTrue(scanner.canSkipLolScan(input, parts));
        verify(streamDetectClient, times(20)).hasLolChampionOrMinion(any());
        for (int second = 5; second < 100; second += 10) {
            verify(extractor).extract(video, second, "null");
            verify(extractor).extract(last, second, "null");
        }
        doReturn(new InMemoryVideoFrame(95, new byte[]{2})).when(extractor).extract(last, 95, "null");
        when(streamDetectClient.hasLolChampionOrMinion(new byte[]{2})).thenReturn(true);
        assertFalse(scanner.canSkipLolScan(input, parts));
        verify(streamDetectClient, times(40)).hasLolChampionOrMinion(any());
        doReturn(new InMemoryVideoFrame(4, new byte[]{1})).when(extractor).extract(video, 5, "null");
        assertFalse(scanner.canSkipLolScan(input, parts));
        verify(streamDetectClient, times(40)).hasLolChampionOrMinion(any());
    }

    @Test public void samplingStopsOnFirstHitOrFailureAndResumesExistingScansDirectly() throws Exception {
        HighlightTimelineScanner scanner = scanner();
        List<SeiMediaClock.Source> parts = Collections.singletonList(new SeiMediaClock.Source(video, 26, 0, Collections.emptyList()));
        when(streamDetectClient.hasLolChampionOrMinion(any())).thenReturn(true).thenThrow(new IllegalStateException("offline"));
        assertFalse(scanner.canSkipLolScan(context, parts));
        assertFalse(scanner.canSkipLolScan(context, parts));
        assertTrue(new File(context.getWorkDirectory(), video.getName() + ".ocr.partial").mkdir());
        assertFalse(scanner.canSkipLolScan(context, parts));
        verify(streamDetectClient, times(2)).hasLolChampionOrMinion(any());
        verify(extractor, times(2)).extract(video, 1, "null");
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
        verify(streamDetectClient, times(6)).detectFrames(any(), anyList());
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
        } catch (StreamMoveException expected) {
            assertEquals("OCR unavailable", expected.getCause().getMessage());
        }
        assertFalse(new File(context.getWorkDirectory(), "P05.mp4.ocr.json").exists());
    }

    @Test public void quietCounterKillSurvivesAnUnrelatedChatPeak() throws Exception {
        File part = temporary.newFile("P01.mp4");
        MediaCmd.command("ffmpeg", "-y", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "testsrc2=size=96x64:rate=1:duration=200", "-c:v", "libx264", "-g", "4", "-sc_threshold", "0", part.toString());
        HighlightProcessContext recording = new HighlightProcessContext(part.getParent(),
                Collections.singletonList(part), temporary.newFolder());
        List<SeiMediaClock.Source> sources = Collections.singletonList(new SeiMediaClock.Source(part, 200, 0,
                Arrays.asList(new SeiMediaClock.Anchor(0, 1796010000000L), new SeiMediaClock.Anchor(200, 1796010200000L))));
        File chat = temporary.newFile("damaku.txt");
        Files.write(chat.toPath(), Arrays.asList("120__SEP__1796010120__SEP__a__SEP__fff",
                "120__SEP__1796010120__SEP__b__SEP__fff", "120__SEP__1796010120__SEP__c__SEP__fff"));

        // 按图片匹配时间，避免两个 OCR 线程的执行顺序改变战斗证据。
        Map<Integer, Double> timestamps = new HashMap<>();
        new FfmpegFrameExtractor().streamKeyFrames(part, 4, "null", 10, frame ->
                timestamps.put(Arrays.hashCode(frame.getJpegData()), frame.getTimestampSeconds()));
        assertEquals(50, timestamps.size());
        when(streamDetectClient.detectFrames(eq(HighlightGame.LOL), anyList())).thenAnswer(call -> {
            List<byte[]> images = call.getArgument(1);
            return Collections.singletonList(counterKill(timestamps.get(Arrays.hashCode(images.get(0)))));
        });
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        HighlightTimelineScanner scanner = scanner();
        List<Frame> frames = scanner.scan(recording, HighlightGame.LOL, sources);
        List<CandidateRecallPlanner.Window> windows = planner.recall(recording, sources, frames, HighlightGame.LOL, null);
        assertEquals(1, windows.size());
        assertEquals(32, windows.get(0).getAnchor(), 0);
        assertTrue(windows.get(0).getStart() <= 24 && windows.get(0).getEnd() > 32);
        assertEquals(50, frames.size());
        // 错场弹幕必须被丢弃，已缓存的画面仍能独立召回同一次反杀。
        Files.write(chat.toPath(), Collections.singletonList("120__SEP__1796096520__SEP__other__SEP__fff"));
        List<Frame> cached = scanner.scan(recording, HighlightGame.LOL, sources);
        assertEquals(50, cached.size());
        List<CandidateRecallPlanner.Window> fallback = planner.recall(recording, sources, cached, HighlightGame.LOL, null);
        assertEquals(1, fallback.size());
        assertEquals(32, fallback.get(0).getAnchor(), 0);
        verify(streamDetectClient, times(50)).detectFrames(eq(HighlightGame.LOL), anyList());
    }

    /** 24、28 秒只有 15% 血量且面临两名敌人，32 秒完成一次击杀并存活。 */
    private LolFrameDetection counterKill(double time) {
        boolean fighting = time >= 24 && time < 32;
        LolFrameDetection row = new LolFrameDetection();
        row.setGame(HighlightGame.LOL);
        row.setWidth(96);
        row.setHeight(64);
        row.setKills(time < 32 ? 0 : 1);
        row.setDeaths(0);
        row.setAssists(0);
        row.setKillFeed(Collections.emptyList());
        row.setMaxHealth(100);
        row.setHealth(fighting ? 15 : time >= 32 ? 20 : 25);
        HealthBars bars = new HealthBars();
        bars.setSelf(bar(45, row.getHealth() / 100.0));
        bars.setAllies(Collections.emptyList());
        bars.setEnemies(fighting ? Arrays.asList(bar(50, .8), bar(35, .8)) : Collections.emptyList());
        row.setHealthBars(bars);
        return row;
    }

    private HealthBar bar(int x, double health) {
        HealthBar bar = new HealthBar();
        bar.setX(x);
        bar.setY(30);
        bar.setHealthRatio(health);
        return bar;
    }

    private List<Frame> scan() throws Exception {
        return scanner().scan(context, HighlightGame.VALORANT, Collections.singletonList(
                new SeiMediaClock.Source(video, 26, 0, Collections.emptyList())));
    }

    private HighlightTimelineScanner scanner() throws Exception {
        HighlightTimelineScanner scanner = new HighlightTimelineScanner();
        Field client = HighlightTimelineScanner.class.getDeclaredField("streamDetectClient");
        client.setAccessible(true);
        client.set(scanner, streamDetectClient);
        Field stream = HighlightTimelineScanner.class.getDeclaredField("frameStreamExtractor");
        stream.setAccessible(true);
        stream.set(scanner, extractor);
        return scanner;
    }
}
