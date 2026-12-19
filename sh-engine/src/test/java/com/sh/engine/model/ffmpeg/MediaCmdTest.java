package com.sh.engine.model.ffmpeg;

import org.junit.Test;

import java.io.IOException;
import java.io.File;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class MediaCmdTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void audioExtractionPreservesLiteralFileNames() throws Exception {
        File source = new File(temp.getRoot(), "source $HOME.wav");
        File target = new File(temp.getRoot(), "output $HOME.wav");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "sine=duration=2:sample_rate=48000", source.toString());
        AudioExtractCmd extraction = new AudioExtractCmd(source, target, 1, 1);
        extraction.execute(10);
        assertTrue(extraction.isSuccess());
        assertEquals(1, MediaCmd.duration(target), .01);
    }

    @Test public void fullLengthAudioCannotHideTruncatedVideo() throws Exception {
        File broken = new File(temp.getRoot(), "short-video.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=c=blue:s=160x90:r=30:d=1", "-f", "lavfi", "-i", "sine=duration=2:sample_rate=48000",
                "-c:v", "libx264", "-c:a", "aac", broken.toString());
        assertEquals(2, MediaCmd.duration(broken), .03);
        try {
            MediaCmd.validateClip(broken, 2);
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
        assertEquals("", MediaCmd.title(source));
        String title = "三杀换命，另一波击杀后生还 \"quoted\"; $(touch " + canary + ")";
        MediaCmd.writeTitle(source, target, title);
        assertEquals(title, MediaCmd.title(target));
        assertFalse(canary.exists());
        for (String track : new String[]{"0:v:0", "0:a:0"}) {
            String before = MediaCmd.command("ffmpeg", "-v", "error", "-i", source.toString(),
                    "-map", track, "-c", "copy", "-f", "hash", "-hash", "sha256", "-");
            String after = MediaCmd.command("ffmpeg", "-v", "error", "-i", target.toString(),
                    "-map", track, "-c", "copy", "-f", "hash", "-hash", "sha256", "-");
            assertEquals(before, after);
        }
        MediaCmd.validateClip(target, 2);
        File missing = new File(temp.getRoot(), "missing-title.mp4");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", target.toString(),
                "-c", "copy", "-metadata", "title=", missing.toString());
        try { MediaCmd.title(missing); fail("Missing generated title treated as legacy"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("Generated media title is missing")); }
    }

    @Test
    public void failedFfmpegRetainsItsErrorAndOriginalCause() throws Exception {
        try {
            MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-i",
                    "missing-media-regression-file.mp4", "-f", "null", "-");
            fail("Missing input must fail");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Local media command failed: ffmpeg"));
            assertTrue(expected.getMessage().contains("missing-media-regression-file.mp4"));
            assertTrue(expected.getMessage().contains("No such file or directory"));
            assertNotNull(expected.getCause());
        }
    }

    @Test
    public void retainedErrorsAreBoundedAndDoNotExposeCredentials() throws Exception {
        try {
            MediaCmd.command("sh", "-c",
                    "printf '%s\\n' 'https://user:secret-pass@example.test/video?enc=secret-query' "
                            + "'Authorization: Bearer secret-bearer' 'Authorization: Basic secret-basic' "
                            + "'token=secret-token' 'cookie=secret-cookie; other=secret-other-cookie' >&2; "
                            + "i=0; while [ $i -lt 1000 ]; do printf '%s\\n' 'decoder diagnostic' >&2; i=$((i+1)); done; exit 1");
            fail("Failed command must propagate");
        } catch (IOException expected) {
            String message = expected.getMessage();
            assertTrue(message.contains("decoder diagnostic"));
            assertTrue(message.contains("[redacted"));
            assertFalse(message.contains("secret-pass"));
            assertFalse(message.contains("secret-query"));
            assertFalse(message.contains("secret-bearer"));
            assertFalse(message.contains("secret-basic"));
            assertFalse(message.contains("secret-token"));
            assertFalse(message.contains("secret-cookie"));
            assertFalse(message.contains("secret-other-cookie"));
            assertTrue(message.length() < 8500);
        }
    }

    @Test
    public void interruptedCommandStillPropagatesInterruption() throws Exception {
        Thread.currentThread().interrupt();
        try {
            MediaCmd.command("ffmpeg", "-version");
            fail("Interrupted command must not start");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
            assertNotNull(expected.getCause());
        } finally {
            Thread.interrupted();
        }
    }
}
