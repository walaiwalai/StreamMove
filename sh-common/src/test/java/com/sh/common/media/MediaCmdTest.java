package com.sh.common.media;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.*;

public class MediaCmdTest {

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
