package com.sh.engine.service;

import com.sh.engine.model.asr.AsrSegment;
import com.sh.engine.model.ffmpeg.AudioExtractCmd;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * ASR (Automatic Speech Recognition) Service interface for audio transcription.
 * <p>
 * This service provides methods to transcribe audio from video files.
 * Multiple implementations can be provided for different ASR providers
 * (e.g., Aliyun, Xunfei, Whisper).
 *
 * @Author : caiwen
 * @Date: 2026/2/19
 */
public interface AsrService {
    /** 识别已提取的音频，时间戳加上源视频中的偏移秒数。 */
    List<AsrSegment> transcribeAudio(File audio, int offsetSeconds);

    /** driver 和本地 Whisper 提取音频最多等待两分钟，旧云端实现沿用自己的时限。 */
    default int extractionTimeoutSeconds() {
        return AudioExtractCmd.TIMEOUT_SECONDS;
    }

    /**
     * Transcribe a segment of the video file.
     * <p>
     * Extracts audio from the specified time range and returns transcribed text segments.
     *
     * @param videoFile    the video file to transcribe
     * @param startSeconds start time in seconds (inclusive)
     * @param endSeconds   end time in seconds (exclusive)
     * @return list of transcribed segments, ordered by time
     */
    default List<AsrSegment> transcribeSegment(File videoFile, int startSeconds, int endSeconds) {
        if (videoFile == null || !videoFile.isFile() || startSeconds < 0 || endSeconds <= startSeconds) {
            throw new IllegalArgumentException("Invalid ASR video interval");
        }
        Path audio;
        try {
            audio = Files.createTempFile("compute-input-", ".wav");
        } catch (IOException error) {
            throw new IllegalStateException("Cannot prepare ASR input", error);
        }
        try {
            AudioExtractCmd command = new AudioExtractCmd(videoFile, audio.toFile(), startSeconds, endSeconds - startSeconds);
            command.execute(extractionTimeoutSeconds());
            if (!command.isSuccess()) { throw new IllegalStateException("Audio extraction failed"); }
            return transcribeAudio(audio.toFile(), startSeconds);
        } finally {
            try {
                Files.deleteIfExists(audio);
            } catch (IOException error) {
                LoggerFactory.getLogger(AsrService.class).warn("ASR temporary input cleanup failed, path: {}", audio, error);
            }
        }
    }
}
