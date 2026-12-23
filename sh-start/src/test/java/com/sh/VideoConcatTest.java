package com.sh;

import com.sh.common.media.MediaCmd;
import com.sh.engine.service.VideoMergeService;
import com.sh.task.highlight.HighlightVideoRenderer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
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
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=c=blue:s=160x90:r=10",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "2",
                "-c:v", "libx264", "-c:a", "aac", source.getPath());
        VideoMergeService service = new VideoMergeService();
        List<String> clips = Arrays.asList(source.getPath(), source.getPath());
        File same = root.resolve("copy $HOME.mp4").toFile();
        File different = root.resolve("aac $HOME.mp4").toFile();
        assertTrue(MediaCmd.concat(clips, same, "copy"));
        assertTrue(service.concatDiffVideos(clips, different));
        assertEquals(4, HighlightVideoRenderer.validateClip(same, 4), .25);
        assertEquals(4, HighlightVideoRenderer.validateClip(different, 4), .25);
    }
}
