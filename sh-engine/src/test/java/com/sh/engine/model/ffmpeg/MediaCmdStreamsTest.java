package com.sh.engine.model.ffmpeg;

import static org.junit.Assert.*;

import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class MediaCmdStreamsTest {
    @Test(timeout = 5000)
    public void cleanupDoesNotWaitForAProcessThatFailedToStart() {
        MediaCmd command = new MediaCmd(Arrays.asList("/nonexistent-streammove-command"),
                new ByteArrayOutputStream(), new ByteArrayOutputStream());
        try {
            command.execute(2);
            fail("Missing executable accepted");
        } catch (StreamerRecordException expected) {
            assertEquals(ErrorEnum.CMD_EXECUTE_ERROR, expected.getErrorEnum());
            assertFalse(command.isTimeout());
        } finally {
            command.killProcess();
        }
    }

    @Test
    public void rawOutputPreservesNonUtf8AndZeroBytes() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        MediaCmd command =
                new MediaCmd(
                        Arrays.asList("printf", "\\000\\377\\012\\015\\177"),
                        output,
                        new ByteArrayOutputStream());
        command.execute(5);
        assertTrue(command.isNormalExit());
        assertArrayEquals(new byte[] {0, (byte) 255, 10, 13, 127}, output.toByteArray());
    }

    @Test
    public void argumentBoundariesPreserveQuotesSpacesAndShellSyntax() {
        String literal = "路径 with spaces ' \" ; $(printf injected)\nend";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        MediaCmd command =
                new MediaCmd(
                        Arrays.asList("printf", "%s", literal),
                        output,
                        new ByteArrayOutputStream());
        command.execute(5);
        assertTrue(command.isNormalExit());
        assertEquals(literal, new String(output.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    public void nonzeroExitKeepsTheCauseAndExitCode() {
        MediaCmd command =
                new MediaCmd(
                        Arrays.asList("sh", "-c", "exit 7"),
                        new ByteArrayOutputStream(),
                        new ByteArrayOutputStream());
        try {
            command.execute(5);
            fail("Nonzero exit accepted");
        } catch (StreamerRecordException expected) {
            assertEquals(ErrorEnum.CMD_EXIT_CODE_UN_NORMAL, expected.getErrorEnum());
            assertNotNull(expected.getCause());
            assertEquals(7, command.getExitCode());
            assertFalse(command.isNormalExit());
        }
    }

    @Test
    public void interruptionDuringExecutionStopsTheCommandAndRestoresTheFlag() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> observed =
                new AtomicReference<>();
        AtomicBoolean interrupted =
                new AtomicBoolean();
        OutputStream signal =
                new OutputStream() {
                    @Override
                    public void write(int value) {
                        started.countDown();
                    }
                };
        MediaCmd command =
                new MediaCmd(
                        Arrays.asList("sh", "-c", "printf started; exec sleep 10"),
                        signal,
                        new ByteArrayOutputStream());
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                command.execute(10);
                            } catch (StreamerRecordException error) {
                                observed.set(error);
                                interrupted.set(Thread.currentThread().isInterrupted());
                            }
                        },
                        "command-interruption-test");
        worker.start();
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertTrue(observed.get() instanceof StreamerRecordException);
            assertTrue(interrupted.get());
        } finally {
            command.killProcess();
            worker.interrupt();
            worker.join(5000);
        }
    }

    @Test
    public void cancelledReuseCannotReportThePreviousSuccessfulExecution() {
        MediaCmd command = new MediaCmd(Arrays.asList("printf", "ok"),
                new ByteArrayOutputStream(), new ByteArrayOutputStream());
        command.execute(5);
        assertTrue(command.isNormalExit());
        Thread.currentThread().interrupt();
        try {
            command.execute(5);
            fail("Cancelled execution accepted");
        } catch (StreamerRecordException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(command.isNormalExit());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void timeoutUsesTheExistingWatchdogContract() {
        MediaCmd command =
                new MediaCmd(
                        Arrays.asList("sh", "-c", "exec sleep 10"),
                        new ByteArrayOutputStream(),
                        new ByteArrayOutputStream());
        command.execute(1);
        assertTrue(command.isTimeout());
        assertFalse(command.isNormalExit());
    }
}
