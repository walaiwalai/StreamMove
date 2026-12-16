package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.GameFrameDetection.LolFrameDetection;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.processor.plugin.highlight.lol.LolRemoteHighlightRules;
import org.junit.Assert;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import com.sh.engine.model.ffmpeg.MediaCmd;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import com.sh.engine.model.highlight.core.HighlightProcessContext;
import com.sh.engine.processor.plugin.highlight.analysis.SeiMediaClock;
import static org.mockito.Mockito.*;

public class FfmpegFrameExtractorTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void coarseWindowsIncludingBothContextMarginsFitTheEvidenceReader() throws Exception {
        File video = new File(temporary.getRoot(), "P01.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-y", "-v", "error", "-f", "lavfi", "-i",
                "testsrc2=size=96x64:rate=1:duration=400", "-c:v", "libx264", "-preset", "ultrafast", video.toString());
        CandidateRecallPlanner planner = new CandidateRecallPlanner();
        SeiMediaClock clock = mock(SeiMediaClock.class);
        when(clock.read(anyList())).thenReturn(Collections.singletonList(new SeiMediaClock.Source(video, 400, 0, Collections.emptyList())));
        Field clockField = CandidateRecallPlanner.class.getDeclaredField("clock");
        clockField.setAccessible(true); clockField.set(planner, clock);
        List<Frame> events = new ArrayList<>();
        for (int second = 0; second < 400; second += 4) {
            LolFrameDetection row = new LolFrameDetection();
            row.setKills(second / 20 * 2);
            row.setDeaths(0);
            row.setAssists(0);
            events.add(new Frame(second, video.getName(), row));
        }
        HighlightProcessContext context = new HighlightProcessContext(temporary.getRoot().toString(),
                Collections.singletonList(video), temporary.newFolder());
        List<CandidateRecallPlanner.Window> windows = planner.recall(context, events, new LolRemoteHighlightRules());
        Assert.assertTrue(windows.size() > 1);
        Assert.assertTrue(windows.stream().allMatch(window -> window.getEnd() - window.getStart() <= 180));
        FfmpegFrameExtractor extractor = new FfmpegFrameExtractor();
        for (CandidateRecallPlanner.Window window : windows) {
            List<FfmpegFrameExtractor.EvidenceFrame> frames = extractor.evidence(video, window.getStart(), window.getEnd(), 30, temporary.newFolder());
            Assert.assertFalse(frames.isEmpty()); Assert.assertTrue(frames.get(0).getPts() >= window.getStart());
            Assert.assertTrue(frames.get(frames.size() - 1).getPts() < window.getEnd());
        }
        try { extractor.evidence(video, 0, 400, 1, temporary.newFolder()); Assert.fail("Unbounded evidence interval accepted"); }
        catch (IllegalArgumentException expected) { }
    }

    @Test
    public void realStreamingSingleFrameAndEvidenceUseTheSharedCommandRunner() throws Exception {
        File video = new File(temporary.getRoot(), "unicode 中文 ' clip.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-y", "-v", "error", "-f", "lavfi",
                "-i", "testsrc2=size=96x64:rate=10:duration=3", "-c:v", "libx264", "-g", "10", video.toString());
        FfmpegFrameExtractor extractor = new FfmpegFrameExtractor();
        List<byte[]> frames = new ArrayList<>();
        Assert.assertEquals(3, extractor.streamKeyFrames(video, 1, "scale=48:32", 10,
                frame -> frames.add(frame.getJpegData())));
        for (byte[] jpeg : frames) {
            Assert.assertEquals(48, ImageIO.read(new ByteArrayInputStream(jpeg)).getWidth());
        }
        Assert.assertEquals(1, extractor.extract(video, 1, "scale=48:32").getTimestampSeconds(), 0);
        List<FfmpegFrameExtractor.EvidenceFrame> evidence = extractor.evidence(
                video, .5, 2.5, .5, temporary.newFolder());
        Assert.assertTrue(evidence.size() >= 3);
        Assert.assertTrue(evidence.get(0).getPts() >= .5);
        Assert.assertTrue(evidence.get(evidence.size() - 1).getPts() < 2.5);
    }

    @Test
    public void sparseKeyFramesKeepFractionalPtsAndNeverFillMissingBuckets() throws Exception {
        File video = new File(temporary.getRoot(), "sparse.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-y", "-v", "error", "-f", "lavfi", "-i",
                "testsrc2=size=96x64:rate=10:duration=20", "-c:v", "libx264", "-g", "83",
                "-sc_threshold", "0", video.toString());
        List<Double> times = new ArrayList<>();
        FfmpegFrameExtractor extractor = new FfmpegFrameExtractor();
        int actual = extractor.streamKeyFrames(video, 4, "null", 10, frame -> times.add(frame.getTimestampSeconds()));
        Assert.assertEquals(3, actual);
        Assert.assertEquals(Arrays.asList(0.0, 8.3, 16.6), times);
    }

    @Test
    public void shouldReadConsecutiveJpegFrames() throws Exception {
        byte[] first = jpeg(Color.RED);
        byte[] second = jpeg(Color.BLUE);
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(new byte[]{1, 2, 3});
        stream.write(first);
        stream.write(second);

        FfmpegFrameExtractor extractor = new FfmpegFrameExtractor();
        ByteArrayInputStream input = new ByteArrayInputStream(stream.toByteArray());

        Assert.assertArrayEquals(first, readNextJpeg(extractor, input));
        Assert.assertArrayEquals(second, readNextJpeg(extractor, input));
        Assert.assertNull(readNextJpeg(extractor, input));
    }

    @Test
    public void shouldRetryPreviousSecondWhenRequestedFrameIsUnavailable() throws Exception {
        FfmpegFrameExtractor extractor = new FfmpegFrameExtractor();

        Assert.assertEquals(Arrays.asList(3600, 3599), extractionTimestamps(extractor, 3600));
        Assert.assertEquals(Arrays.asList(0), extractionTimestamps(extractor, 0));
    }

    private byte[] readNextJpeg(FfmpegFrameExtractor extractor, InputStream input) throws Exception {
        Method method = FfmpegFrameExtractor.class.getDeclaredMethod("readNextJpeg", InputStream.class);
        method.setAccessible(true);
        return (byte[]) method.invoke(extractor, input);
    }

    @SuppressWarnings("unchecked")
    private List<Integer> extractionTimestamps(
            FfmpegFrameExtractor extractor,
            int timestampSeconds) throws Exception {
        Method method = FfmpegFrameExtractor.class.getDeclaredMethod(
                "extractionTimestamps", int.class);
        method.setAccessible(true);
        return (List<Integer>) method.invoke(extractor, timestampSeconds);
    }

    private byte[] jpeg(Color color) throws Exception {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                image.setRGB(x, y, color.getRGB());
            }
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Assert.assertTrue(ImageIO.write(image, "jpg", output));
        return output.toByteArray();
    }
}
