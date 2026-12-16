package com.sh.engine.service.impl;

import com.sh.engine.model.highlight.VideoInterval;
import com.sh.engine.model.highlight.core.HighlightMaskPlan;
import com.sh.engine.model.ffmpeg.MediaCmd;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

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

    @Test(timeout = 120000)
    public void coverRetainsAllSourceFramesAndAudioAcrossMultipleClips() throws Exception {
        Path root = temp.newFolder("cover-media").toPath();
        File source = root.resolve("source 中文 ' $HOME.mp4").toFile();
        run("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i",
                "color=c=red:s=320x180:r=30:d=1[r];color=c=blue:s=320x180:r=30:d=2[b];[r][b]concat=n=2:v=1:a=0",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", source.getPath());
        List<VideoInterval> intervals = Arrays.asList(new VideoInterval(source, 0, 1), new VideoInterval(source, 1, 3));
        VideoMergeServiceImpl service = new VideoMergeServiceImpl();
        File single = root.resolve("single.mp4").toFile();
        assertTrue(service.mergeVerticalHighlightWithCover(Collections.singletonList(new VideoInterval(source, 0, 3)),
                single, "Neutral cover", HighlightMaskPlan.empty()));
        assertAlignedOutput(single);
        File horizontal = root.resolve("horizontal $HOME.mp4").toFile();
        assertTrue(service.mergeHighlightWithCover(intervals, horizontal, "Neutral cover", HighlightMaskPlan.empty()));
        assertAlignedOutput(horizontal);
        File vertical = root.resolve("vertical.mp4").toFile();
        assertTrue(service.mergeVerticalHighlightWithCover(intervals, vertical, "Neutral cover", HighlightMaskPlan.empty()));
        assertAlignedOutput(vertical);
    }

    /** 不只检查滤镜文本：解码实际成片，核对首尾画面与封面前后音频能量。 */
    @Test(timeout = 30000)
    public void concatPreservesLiteralPathsAndDurationForBothAudioModes() throws Exception {
        Path root = temp.newFolder("concat media").toPath();
        File source = root.resolve("input ' $HOME.mp4").toFile();
        run("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=c=blue:s=160x90:r=10",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "2",
                "-c:v", "libx264", "-c:a", "aac", source.getPath());
        VideoMergeServiceImpl service = new VideoMergeServiceImpl();
        List<String> clips = Arrays.asList(source.getPath(), source.getPath());
        File same = root.resolve("copy $HOME.mp4").toFile();
        File different = root.resolve("aac $HOME.mp4").toFile();
        assertTrue(service.concatWithSameVideo(clips, same));
        assertTrue(service.concatDiffVideos(clips, different));
        assertEquals(4, MediaCmd.validateClip(same, 4), .25);
        assertEquals(4, MediaCmd.validateClip(different, 4), .25);
    }

    private void assertAlignedOutput(File output) throws Exception {
        assertEquals(4, MediaCmd.validateClip(output, 4), .12);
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
