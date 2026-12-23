package com.sh.common.media;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class VideoCoverCmdTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void sourceCannotBeDeletedAsAnOldCover() throws Exception {
        File video = temporary.newFile("source.mp4");
        byte[] original = {1, 2, 3};
        Files.write(video.toPath(), original);
        try {
            VideoCoverCmd.extract(video, new File(temporary.getRoot(), "./source.mp4"));
            fail("Expected a separate output file");
        } catch (IllegalArgumentException expected) {
            assertArrayEquals(original, Files.readAllBytes(video.toPath()));
        }
    }

    @Test
    public void failedExtractionDoesNotLeaveTheOldCover() throws Exception {
        File cover = temporary.newFile("cover.jpg");
        Files.write(cover.toPath(), new byte[]{1});
        try {
            VideoCoverCmd.extract(temporary.newFile("broken.mp4"), cover);
            fail("Expected invalid media to fail");
        } catch (IOException expected) {
            assertFalse(cover.exists());
        }
    }
}
