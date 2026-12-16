package com.sh.engine.model.ffmpeg;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

public class VideoSizeDetectCmdTest {

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void detectsSizeFromLiteralPathContainingSpacesAndShellCharacters() throws Exception {
        File source = new File(temporary.newFolder("record with spaces"), "中文 $HOME ' sample.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=c=green:s=160x90:r=10:d=1", "-c:v", "libx264", source.getAbsolutePath());

        VideoSizeDetectCmd command = new VideoSizeDetectCmd(source.getAbsolutePath());
        command.execute(10);
        Assert.assertTrue(command.isNormalExit());
        Assert.assertEquals(160, command.getWidth());
        Assert.assertEquals(90, command.getHeight());
    }
}
