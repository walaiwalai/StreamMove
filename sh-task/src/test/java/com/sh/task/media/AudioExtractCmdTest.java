package com.sh.task.media;

import com.sh.common.media.MediaCmd;
import com.sh.common.media.VideoDurationDetectCmd;

import org.junit.Test;

import java.io.File;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class AudioExtractCmdTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test public void audioExtractionPreservesLiteralFileNames() throws Exception {
        File source = new File(temp.getRoot(), "source $HOME.wav");
        File target = new File(temp.getRoot(), "output $HOME.wav");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "sine=duration=2:sample_rate=48000", source.toString());
        AudioExtractCmd extraction = new AudioExtractCmd(source, target, 1, 1);
        extraction.execute(10);
        assertTrue(extraction.isSuccess());
        VideoDurationDetectCmd duration = new VideoDurationDetectCmd(target.getAbsolutePath());
        duration.execute(10);
        assertEquals(1, duration.getDurationSeconds(), .01);
    }
}
