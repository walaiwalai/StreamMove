package com.sh.task.media;

import com.sh.common.media.AbstractCmd;

import java.io.File;
import java.util.Arrays;

/**
 * FFmpeg command for extracting audio from video segments.
 * <p>
 * Used for ASR (Automatic Speech Recognition) processing.
 * Outputs WAV format with 16kHz sample rate, mono channel, 16-bit PCM.
 *
 * @Author : caiwen
 * @Date: 2026/2/19
 */
public class AudioExtractCmd extends AbstractCmd {

    public static final int TIMEOUT_SECONDS = 120;
    private final File outputFile;

    /**
     * Creates an audio extraction command.
     *
     * @param inputFile       the input video file
     * @param outputFile      the output audio file (should end with .wav)
     * @param startSeconds    start time in seconds
     * @param durationSeconds duration in seconds
     */
    public AudioExtractCmd(File inputFile, File outputFile, int startSeconds, int durationSeconds) {
        super(Arrays.asList("ffmpeg", "-nostdin", "-ss", String.valueOf(startSeconds),
                "-i", inputFile.getAbsolutePath(), "-t", String.valueOf(durationSeconds),
                "-vn", "-ar", "16000", "-ac", "1", "-acodec", "pcm_s16le", "-y",
                outputFile.getAbsolutePath()), null);
        this.outputFile = outputFile;
    }

    @Override
    protected void processOutputLine(String line) {
    }

    @Override
    protected void processErrorLine(String line) {
    }

    public boolean isSuccess() {
        return isNormalExit() && outputFile.exists() && outputFile.length() > 0;
    }
}
