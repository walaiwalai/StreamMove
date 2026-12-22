package com.sh.task.highlight;

import com.sh.common.delivery.HighlightGame;

import com.sh.task.model.VideoInterval;
import com.sh.task.model.HighlightMaskPlan;
import com.sh.common.media.MediaCmd;
import com.sh.common.media.VideoDurationDetectCmd;
import com.sh.common.media.VideoSizeDetectCmd;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 合成媒体回归：横竖版封面不能遮挡首击，也不能截掉片段边界、尾帧或原声。 */
public class VideoMergeCoverTimingTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void highlightHeaderLeavesTheEntireGameAreaTransparent() throws Exception {
        File file = temp.newFile("header.png");
        writeCover("英雄联盟｜fixture：连续操作", 1080, 1920, 352, file);
        BufferedImage image = ImageIO.read(file);
        int textPixels = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int alpha = image.getRGB(x, y) >>> 24;
                if (y >= 352) { assertEquals(0, alpha); }
                else if (alpha > 200) { textPixels++; }
            }
        }
        assertTrue(textPixels > 100);
    }

    @Test public void longVideoCoverUsesThreeReadableWhiteLines() throws Exception {
        File imageFile = temp.newFile("title.png");
        writeCover("TES-369-local 2026-12-04-18-06-10 直播精彩片段",
                1080, 1920, 1920, imageFile);
        BufferedImage image = ImageIO.read(imageFile);
        boolean[] whiteRows = new boolean[image.getHeight()];
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                Color pixel = new Color(image.getRGB(x, y), true);
                if (pixel.getAlpha() > 200 && pixel.getRed() > 200
                        && pixel.getGreen() > 200 && pixel.getBlue() > 200) {
                    assertTrue(x >= 60 && x < 1020);
                    whiteRows[y] = true;
                }
            }
        }
        int bands = 0, first = -1, previous = -20;
        for (int y = 0; y < whiteRows.length; y++) {
            if (!whiteRows[y]) { continue; }
            if (y - previous > 10) {
                if (first >= 0) { assertTrue(previous - first >= 40); }
                bands++;
                first = y;
            }
            previous = y;
        }
        assertTrue(previous - first >= 40);
        assertEquals(3, bands);
    }

    private void writeCover(String title, int width, int height, int titleHeight, File target) throws Exception {
        Method render = HighlightVideoRenderer.class.getDeclaredMethod("writeCover",
                String.class, int.class, int.class, int.class, File.class);
        render.setAccessible(true);
        render.invoke(null, title, width, height, titleHeight, target);
    }

    @Test(timeout = 120000)
    public void coverRetainsAllSourceFramesAndAudioAcrossMultipleClips() throws Exception {
        Path root = temp.newFolder("cover-media").toPath();
        File source = root.resolve("source 中文 ' $HOME.mp4").toFile();
        run("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i",
                "color=c=red:s=320x180:r=30:d=1[r];color=c=blue:s=320x180:r=30:d=2[b];[r][b]concat=n=2:v=1:a=0",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", source.getPath());
        List<VideoInterval> intervals = Arrays.asList(new VideoInterval(source, 0, 1), new VideoInterval(source, 1, 3));
        HighlightVideoRenderer service = new HighlightVideoRenderer();
        File single = root.resolve("single.mp4").toFile();
        assertTrue(service.mergeWithCover(Collections.singletonList(new VideoInterval(source, 0, 3)),
                single, "Neutral cover", HighlightMaskPlan.empty(), HighlightGame.LOL));
        assertAlignedOutput(single, 1080, 1920);
        File horizontal = root.resolve("horizontal $HOME.mp4").toFile();
        assertTrue(service.mergeWithCover(intervals, horizontal, "Neutral cover", HighlightMaskPlan.empty(), HighlightGame.VALORANT));
        assertAlignedOutput(horizontal, 320, 180);
        File vertical = root.resolve("vertical.mp4").toFile();
        assertTrue(service.mergeWithCover(intervals, vertical, "Neutral cover", HighlightMaskPlan.empty(), HighlightGame.LOL));
        assertAlignedOutput(vertical, 1080, 1920);
    }

    @Test public void fullLengthAudioCannotHideTruncatedVideo() throws Exception {
        File broken = new File(temp.getRoot(), "short-video.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=c=blue:s=160x90:r=30:d=1", "-f", "lavfi", "-i", "sine=duration=2:sample_rate=48000",
                "-c:v", "libx264", "-c:a", "aac", broken.toString());
        VideoDurationDetectCmd duration = new VideoDurationDetectCmd(broken.getAbsolutePath());
        duration.execute(10);
        assertEquals(2, duration.getDurationSeconds(), .03);
        try {
            HighlightVideoRenderer.validateClip(broken, 2);
            fail("Container duration masked a missing second of video");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("duration"));
        }
    }

    @Test public void generatedTitleRoundTripsWithoutShellExpansionOrMediaReencoding() throws Exception {
        File source = new File(temp.getRoot(), "source with spaces.mp4");
        File target = new File(temp.getRoot(), "titled.mp4"), canary = new File(temp.getRoot(), "unexpected-file");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i",
                "color=c=blue:s=160x90:r=10", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", "2", "-c:v", "libx264", "-c:a", "aac", "-metadata", "title=legacy source title", source.toString());
        assertEquals("", HighlightVideoRenderer.title(source));
        String title = "三杀换命，另一波击杀后生还 \"quoted\"; $(touch " + canary + ")";
        HighlightVideoRenderer.writeTitle(source, target, title);
        assertEquals(title, HighlightVideoRenderer.title(target));
        assertFalse(canary.exists());
        for (String track : new String[]{"0:v:0", "0:a:0"}) {
            String before = MediaCmd.command("ffmpeg", "-v", "error", "-i", source.toString(),
                    "-map", track, "-c", "copy", "-f", "hash", "-hash", "sha256", "-");
            String after = MediaCmd.command("ffmpeg", "-v", "error", "-i", target.toString(),
                    "-map", track, "-c", "copy", "-f", "hash", "-hash", "sha256", "-");
            assertEquals(before, after);
        }
        HighlightVideoRenderer.validateClip(target, 2);
        File missing = new File(temp.getRoot(), "missing-title.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", target.toString(),
                "-c", "copy", "-metadata", "title=", missing.toString());
        try { HighlightVideoRenderer.title(missing); fail("Missing generated title treated as legacy"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("Generated media title is missing")); }
    }

    /** 核对游戏版式及封面前后的画面、原声与时长。 */
    private void assertAlignedOutput(File output, int width, int height) throws Exception {
        VideoSizeDetectCmd size = new VideoSizeDetectCmd(output.getAbsolutePath());
        size.execute(10);
        assertEquals(width, size.getWidth());
        assertEquals(height, size.getHeight());
        assertEquals(4, HighlightVideoRenderer.validateClip(output, 4), .12);
        byte[] beforeChange = centerPixel(output, 1.9);
        assertTrue("Cover displaced the first second of action", (beforeChange[0] & 255) > 200);
        byte[] first = centerPixel(output, 1.1);
        byte[] middle = centerPixel(output, 2.1);
        byte[] last = centerPixel(output, 3.9);
        assertTrue("First source frame is obscured", (first[0] & 255) > 200 && (first[2] & 255) < 50);
        assertTrue("Clip boundary was lost", (middle[2] & 255) > 200);
        assertTrue("Final source frame was lost", (last[2] & 255) > 200);
        byte[] pcm = run("ffmpeg", "-v", "error", "-i", output.getPath(),
                "-vn", "-ac", "2", "-ar", "48000", "-f", "s16le", "-");
        assertTrue("Cover audio must be silent", energy(pcm, .1, .9) < 5);
        assertTrue("Beginning source audio was lost", energy(pcm, 1.1, 1.8) > 500);
        assertTrue("Ending source audio was lost", energy(pcm, 3.5, 3.9) > 500);
    }

    /** 从游戏区域中央取实际 RGB，竖版留白不能影响颜色断言。 */
    private byte[] centerPixel(File output, double second) throws Exception {
        return run("ffmpeg", "-v", "error", "-ss", Double.toString(second), "-i", output.getPath(),
                "-frames:v", "1", "-vf", "crop=2:2:(iw-2)/2:(ih-2)/2,scale=1:1",
                "-pix_fmt", "rgb24", "-f", "rawvideo", "-");
    }

    /** 48kHz 双声道有符号 16 位 PCM 的 RMS；区分静音封面和保留的原声。 */
    private double energy(byte[] pcm, double from, double to) {
        double total = 0;
        int start = (int) (from * 48000) * 4;
        int end = Math.min(pcm.length, (int) (to * 48000) * 4);
        for (int offset = start; offset < end; offset += 2) {
            short value = (short) ((pcm[offset] & 255) | (pcm[offset + 1] << 8));
            total += (double) value * value;
        }
        return Math.sqrt(total / ((end - start) / 2.0));
    }

    /** 媒体生成和解码共用正式命令框架，失败、超时与中断均不能静默通过。 */
    private byte[] run(String... arguments) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        MediaCmd command = new MediaCmd(Arrays.asList(arguments), output, errors);
        command.execute(60);
        if (!command.isNormalExit()) { throw new IOException(new String(errors.toByteArray(), StandardCharsets.UTF_8)); }
        return output.toByteArray();
    }
}
