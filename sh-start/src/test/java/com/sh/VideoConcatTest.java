package com.sh;

import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.media.MediaCmd;
import com.sh.common.media.VideoConcatCmd;
import com.sh.engine.service.VideoMergeService;
import com.sh.task.highlight.HighlightVideoRenderer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 用相同的媒体样本验证录制端和加工端共用的分片拼接。 */
public class VideoConcatTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    /** 相同和不同来源的分片均按原路径合并，分别复制和重编码音频。 */
    @Test(timeout = 30000)
    public void concatPreservesLiteralPathsAndDurationForBothAudioModes() throws Exception {
        Path root = temporary.newFolder("concat media").toPath();
        File source = root.resolve("input ' $HOME.mp4").toFile();
        File intro = new File(temporary.newFolder("opening"), source.getName());
        // 片头与正文可能同名，用不同时长识别第二次转封装覆盖了第一次的情况。
        for (File input : Arrays.asList(intro, source)) {
            MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=c=blue:s=160x90:r=10",
                    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", input.equals(intro) ? "1" : "2",
                    "-c:v", "libx264", "-c:a", "ac3", input.getPath());
        }
        VideoMergeService service = new VideoMergeService();
        List<String> clips = Arrays.asList(intro.getPath(), source.getPath());
        File same = root.resolve("copy $HOME.mp4").toFile();
        File different = root.resolve("aac $HOME.mp4").toFile();
        assertTrue(VideoConcatCmd.concat(Arrays.asList(intro, source), same));
        assertTrue(service.concatDiffVideos(clips, different));
        assertEquals(3, HighlightVideoRenderer.validateClip(same, 3), .25);
        assertEquals(3, HighlightVideoRenderer.validateClip(different, 3), .25);
        assertEquals("ac3", audioCodec(same));
        assertEquals("aac", audioCodec(different));
    }

    /** 非 H.264 输入转封装失败时，仅清理本轮创建的文件。 */
    @Test(timeout = 30000)
    public void failedRemuxPreservesExistingFilesAndRemovesItsTemporaryOutput() throws Exception {
        File root = temporary.getRoot();
        File input = new File(root, "P01.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=s=160x90:d=1", "-c:v", "mpeg4", input.getPath());
        Path existing = Files.write(root.toPath().resolve("P01-processd.mp4"), new byte[]{1});
        try {
            new VideoMergeService().concatDiffVideos(Arrays.asList(input.getPath()), new File(root, "merged.mp4"));
            fail("Expected the H.264 bitstream filter to reject MPEG-4 video");
        } catch (StreamMoveException expected) {
            assertEquals(ErrorCode.CMD_EXIT_CODE_UN_NORMAL, expected.getErrorCode());
        }
        assertTrue(input.length() > 0);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(existing));
        assertEquals(2, root.list().length);
    }

    /** 使用非 AAC 源轨，才能区分音频复制和转码。 */
    private String audioCodec(File video) throws Exception {
        return MediaCmd.command("ffprobe", "-v", "error", "-select_streams", "a:0",
                "-show_entries", "stream=codec_name", "-of", "default=nw=1:nk=1", video.getPath()).trim();
    }
}
