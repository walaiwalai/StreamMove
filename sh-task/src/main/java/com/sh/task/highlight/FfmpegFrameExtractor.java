package com.sh.task.highlight;

import org.apache.commons.exec.LogOutputStream;
import java.util.regex.MatchResult;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.task.model.InMemoryVideoFrame;
import com.sh.task.model.VideoInterval;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.output.NullOutputStream;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import com.sh.common.media.MediaCmd;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一使用 FFmpeg 输出内存单帧、粗扫关键帧和带时间戳的本地证据帧。
 */
@Component
@Slf4j
public class FfmpegFrameExtractor {
    public static final class EvidenceFrame {
        private final double pts;
        private final File image;

        private EvidenceFrame(double pts, File image) {
            this.pts = pts;
            this.image = image;
        }

        public double getPts() {
            return pts;
        }

        public File getImage() {
            return image;
        }
    }

    /** 取出本地精审所需的画面并保留解码时间戳。 */
    public List<EvidenceFrame> evidence(
            File video, double from, double to, double interval, File directory) {
        if (video == null
                || !video.isFile()
                || !Double.isFinite(from)
                || !Double.isFinite(to)
                || !Double.isFinite(interval)
                || from < 0
                || to <= from
                || interval < MIN_EVIDENCE_INTERVAL_SECONDS
                || to - from > MAX_EVIDENCE_WINDOW_SECONDS) {
            throw new IllegalArgumentException("Invalid local evidence interval");
        }
        return extractEvidence(video, from, to, "isnan(prev_selected_t)+gte(t-prev_selected_t," + interval + ")", directory);
    }

    /** 同一次解码取各目标时刻之后的第一帧，保留原始 PTS，不重复生成区间外的帧。 */
    List<EvidenceFrame> coverFrames(VideoInterval interval, double anchor, File directory) {
        double from = Math.max(interval.getSecondFromVideoStart(), anchor + COVER_OFFSETS[0]);
        double to = Math.min(interval.getSecondToVideoEnd(), anchor + COVER_OFFSETS[COVER_OFFSETS.length - 1] + MIN_EVIDENCE_INTERVAL_SECONDS);
        // 先定位到整秒，避免小数 seek 按视频时基取整后把结束点的帧算到区间内。
        double seek = Math.floor(from);
        List<String> conditions = new ArrayList<>();
        for (double offset : COVER_OFFSETS) {
            double time = anchor + offset;
            if (time >= from && time < to) {
                conditions.add(String.format(Locale.ROOT, "eq(selected_n,%d)*gte(t,%.6f)", conditions.size(), time - seek));
            }
        }
        if (conditions.isEmpty()) { return Collections.emptyList(); }
        String selection = String.format(Locale.ROOT, "lt(t,%.6f)*(%s)", to - seek, String.join("+", conditions));
        return extractEvidence(interval.getFromVideo(), seek, to, selection, directory);
    }

    /** 精审与封面共用取帧许可、文件清理和图片时间校验。 */
    private List<EvidenceFrame> extractEvidence(File video, double from, double to, String selection, File directory) {
        acquirePermit();
        File log = new File(directory, "frames.log");
        try {
            Files.createDirectories(directory.toPath());
            File[] previous =
                    directory.listFiles((dir, name) -> name.matches("evidence-[0-9]{5}\\.jpg"));
            if (previous != null) {
                for (File file : previous) {
                    Files.delete(file.toPath());
                }
            }
            try (OutputStream errors = Files.newOutputStream(log.toPath())) {
                MediaCmd command =
                        new MediaCmd(
                                evidenceArguments(video, from, to, selection, directory),
                                NullOutputStream.NULL_OUTPUT_STREAM,
                                errors);
                command.execute(EVIDENCE_TIMEOUT_SECONDS);
                if (!command.isNormalExit()) {
                    throw new IOException("Local evidence extraction timed out");
                }
            }
            return evidenceMapping(log, directory, from);
        } catch (IOException error) {
            throw analysisError("Cannot extract local evidence", error);
        } finally {
            FFMPEG_PERMITS.release();
        }
    }

    /** 证据取帧使用 select 保留真实 PTS，不能用固定 fps 桶伪造时间戳。 */
    private static List<String> evidenceArguments(
            File video, double from, double to, String selection, File directory) {
        String length = String.format(Locale.ROOT, "%.6f", to - from);
        return Arrays.asList(
                "ffmpeg",
                "-nostdin",
                "-hide_banner",
                "-y",
                "-xerror",
                "-ss",
                String.format(Locale.ROOT, "%.6f", from),
                "-t",
                length,
                "-i",
                video.toString(),
                "-an",
                "-vf",
                "trim=duration="
                        + length
                        + ",select='" + selection + "',scale='min(1920,iw)':-2,showinfo",
                "-fps_mode",
                "vfr",
                "-q:v",
                "4",
                new File(directory, "evidence-%05d.jpg").toString());
    }

    /** showinfo 中的解码 PTS 必须与实际输出图片逐一对应，缺帧即失败。 */
    private static List<EvidenceFrame> evidenceMapping(File log, File directory, double from)
            throws IOException {
        String text = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        Matcher matches = FRAME_PTS.matcher(text);
        List<EvidenceFrame> result = new ArrayList<>();
        while (matches.find()) {
            int index = Integer.parseInt(matches.group(1));
            double pts = from + Double.parseDouble(matches.group(2));
            File image =
                    new File(directory, String.format(Locale.ROOT, "evidence-%05d.jpg", index + 1));
            if (index != result.size() || !Double.isFinite(pts) || !image.isFile()) {
                throw new IOException("Evidence PTS/image mapping is incomplete");
            }
            result.add(new EvidenceFrame(pts, image));
        }
        if (result.isEmpty()) {
            throw new IOException("No decodable evidence frames");
        }
        return result;
    }

    private static final double[] COVER_OFFSETS = {-1.5, -1, -.5, -.2, .2, .6};
    private static final Pattern FRAME_PTS = Pattern.compile("\\bn:\\s*([0-9]+).*?pts_time:([-0-9.eE+]+)");
    private static final double MIN_EVIDENCE_INTERVAL_SECONDS = .2;
    private static final int MAX_EVIDENCE_WINDOW_SECONDS = 200;
    private static final int EVIDENCE_TIMEOUT_SECONDS = 120;
    private static final int FRAME_EXTRACTION_TIMEOUT_SECONDS = 60;
    private static final int READER_FINISH_TIMEOUT_SECONDS = 30;
    private static final int ACCURATE_SEEK_PRE_ROLL_SECONDS = 5;
    private static final int NEAREST_FRAME_FALLBACK_SECONDS = 1;
    private static final int JPEG_START_MARKER = 0xD8;
    private static final int JPEG_END_MARKER = 0xD9;
    private static final int MARKER_PREFIX = 0xFF;
    private static final int FRAME_PIPE_BUFFER_BYTES = 64 * 1024;
    private static final int MAX_FRAME_BYTES = 10 * 1024 * 1024;
    private static final Semaphore FFMPEG_PERMITS = new Semaphore(2, true);

    /** 每个时间桶最多选一张实际关键帧，稀疏 GOP 不补帧，保留原始展示时间。 */
    public int streamKeyFrames(File video, int interval, String filter, long timeout,
                               FrameConsumer consumer) {
        if (video == null || !video.isFile() || interval <= 0 || timeout <= 0
                || StringUtils.isBlank(filter) || consumer == null) {
            throw new IllegalArgumentException("Invalid keyframe stream arguments");
        }
        acquirePermit();
        try {
            return streamWithPermit(
                    keyFrameArguments(video, interval, filter), timeout, consumer, new KeyFrameTimes());
        } finally {
            FFMPEG_PERMITS.release();
        }
    }

    /** FFmpeg 的两个输出流由现有命令执行器分别读取，按 showinfo 序号与 JPEG 一一配对。 */
    private static final class KeyFrameTimes extends LogOutputStream {
        private static final int MAX_PENDING_TIMES = 128;
        private final ArrayBlockingQueue<MatchResult> timestamps = new ArrayBlockingQueue<>(MAX_PENDING_TIMES);

        @Override
        protected void processLine(String line, int level) {
            Matcher match = FRAME_PTS.matcher(line);
            if (match.find()) {
                timestamps.add(match.toMatchResult());
            }
        }

        private double next(int index) throws IOException {
            try {
                MatchResult match = timestamps.poll(READER_FINISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (match == null || Integer.parseInt(match.group(1)) != index) {
                    throw new IOException("Missing keyframe timestamp at index " + index);
                }
                return Double.parseDouble(match.group(2));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while reading keyframe time", error);
            }
        }
    }

    /** JPEG 流只负责消费帧，进程执行、超时和退出检查复用 AbstractCmd。 */
    private int streamWithPermit(List<String> arguments, long timeoutSeconds,
                                 FrameConsumer frameConsumer, KeyFrameTimes times) {
        ThreadPoolExecutor readerExecutor = createReaderExecutor();
        try (PipedInputStream input = new PipedInputStream(FRAME_PIPE_BUFFER_BYTES);
                PipedOutputStream output = new PipedOutputStream(input)) {
            MediaCmd command = new MediaCmd(arguments, output,
                    times == null ? NullOutputStream.NULL_OUTPUT_STREAM : times);
            Future<Integer> reader = readerExecutor.submit(() -> {
                try { return readFrames(input, frameConsumer, times); }
                catch (IOException | RuntimeException error) {
                    command.killProcess();
                    throw error;
                }
            });
            try {
                command.execute(timeoutSeconds);
                output.close();
                if (!command.isNormalExit()) {
                    throw analysisError("FFmpeg frame stream timed out", null);
                }
                int count = reader.get(READER_FINISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (times != null && !times.timestamps.isEmpty()) {
                    throw new IOException("Keyframe timestamp without corresponding image");
                }
                return count;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw analysisError("Frame reader interrupted", error);
            } catch (ExecutionException | TimeoutException error) {
                throw analysisError("Cannot finish FFmpeg frame reader", error);
            } finally {
                command.killProcess();
                reader.cancel(true);
            }
        } catch (IOException error) {
            throw analysisError("Cannot consume FFmpeg frame stream", error);
        } finally {
            readerExecutor.shutdownNow();
        }
    }

    /**
     * 按指定时间随机抽取单张内存 JPEG；快速 seek 失败时使用预解码重试。
     *
     * @param sourceVideo 源视频
     * @param timestampSeconds 视频内时间戳
     * @param cropExpression FFmpeg 画面过滤器
     * @return 未落盘的 JPEG 帧
     */
    public InMemoryVideoFrame extract(File sourceVideo,
                                      int timestampSeconds,
                                      String cropExpression) {
        if (sourceVideo == null || !sourceVideo.isFile()
                || timestampSeconds < 0 || StringUtils.isBlank(cropExpression)) {
            throw new IllegalArgumentException("invalid FFmpeg frame extraction arguments");
        }
        acquirePermit();
        try {
            for (Integer extractionSecond : extractionTimestamps(timestampSeconds)) {
                byte[] jpegData = extractAtTimestamp(
                        sourceVideo, extractionSecond, cropExpression);
                if (jpegData == null) {
                    continue;
                }
                if (extractionSecond != timestampSeconds) {
                    log.warn("frame extraction used previous decodable timestamp, "
                                    + "video: {}, requested: {}s, actual: {}s",
                            sourceVideo.getAbsolutePath(), timestampSeconds, extractionSecond);
                }
                return new InMemoryVideoFrame(extractionSecond, jpegData);
            }
            throw analysisError("cannot extract frame at or before " + timestampSeconds
                    + "s from " + sourceVideo.getAbsolutePath(), null);
        } finally {
            FFMPEG_PERMITS.release();
        }
    }

    private byte[] extractAtTimestamp(File sourceVideo,
                                      int timestampSeconds,
                                      String cropExpression) {
        byte[] jpegData = tryExtract(sourceVideo, timestampSeconds, cropExpression, 0);
        return jpegData != null ? jpegData : tryExtract(
                sourceVideo, timestampSeconds, cropExpression, ACCURATE_SEEK_PRE_ROLL_SECONDS);
    }

    /**
     * 视频容器时长可能略大于最后可解码帧，目标秒无帧时统一回退到相邻前一秒。
     */
    private List<Integer> extractionTimestamps(int timestampSeconds) {
        List<Integer> timestamps = new ArrayList<>(2);
        timestamps.add(timestampSeconds);
        int fallbackSecond = Math.max(0, timestampSeconds - NEAREST_FRAME_FALLBACK_SECONDS);
        if (fallbackSecond != timestampSeconds) {
            timestamps.add(fallbackSecond);
        }
        return timestamps;
    }

    private byte[] tryExtract(File sourceVideo,
                              int timestampSeconds,
                              String cropExpression,
                              int preRollSeconds) {
        List<InMemoryVideoFrame> frames = new ArrayList<>(1);
        try {
            streamWithPermit(singleFrameArguments(sourceVideo, timestampSeconds,
                    cropExpression, preRollSeconds), FRAME_EXTRACTION_TIMEOUT_SECONDS, frames::add, null);
            return frames.isEmpty() ? null : frames.get(0).getJpegData();
        } catch (StreamMoveException error) {
            if (error.getErrorCode() == ErrorCode.CMD_EXIT_CODE_UN_NORMAL) {
                return null;
            }
            throw error;
        }
    }

    /** 只解关键帧。按时间桶选择，避免 fps 滤镜在长 GOP 中复制同一画面。 */
    private List<String> keyFrameArguments(File video, int interval, String filter) {
        String sampling = String.format(Locale.ROOT,
                "select='isnan(prev_selected_t)+gt(floor(t/%1$d),floor(prev_selected_t/%1$d))',%2$s,showinfo=checksum=0",
                interval, filter);
        return Arrays.asList("ffmpeg", "-nostdin", "-hide_banner", "-nostats", "-xerror",
                "-skip_frame", "nokey", "-i", video.getAbsolutePath(), "-an", "-vf", sampling,
                "-fps_mode", "passthrough", "-q:v", "5", "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1");
    }

    /** 单帧 seek 和过滤器使用独立参数传递，不经过 shell。 */
    private List<String> singleFrameArguments(File sourceVideo,
                                            int timestampSeconds,
                                            String cropExpression,
                                            int preRollSeconds) {
        int inputSeekSecond = Math.max(0, timestampSeconds - preRollSeconds);
        int outputSeekSecond = timestampSeconds - inputSeekSecond;
        List<String> arguments = new ArrayList<>(
                        Arrays.asList(
                "ffmpeg",
                                "-nostdin", "-hide_banner", "-loglevel", "error",
                "-ss", String.valueOf(inputSeekSecond), "-accurate_seek",
                "-i", sourceVideo.getAbsolutePath()));
        if (outputSeekSecond > 0) {
            arguments.addAll(Arrays.asList("-ss", String.valueOf(outputSeekSecond)));
        }
        arguments.addAll(Arrays.asList(
                "-an", "-vf", cropExpression, "-frames:v", "1", "-q:v", "5",
                "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1"));
        return arguments;
    }

    private ThreadPoolExecutor createReaderExecutor() {
        return new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1),
                runnable -> new Thread(runnable, "highlight-ffmpeg-frame-reader"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private int readFrames(InputStream inputStream,
                           FrameConsumer frameConsumer, KeyFrameTimes times) throws IOException {
        int frameIndex = 0;
        try (InputStream stream = inputStream) {
            byte[] jpegData;
            while ((jpegData = readNextJpeg(stream)) != null) {
                double pts = times == null ? 0 : times.next(frameIndex);
                frameConsumer.accept(new InMemoryVideoFrame(pts, jpegData));
                frameIndex++;
            }
        }
        return frameIndex;
    }

    /**
     * 按 JPEG 起止标记从 FFmpeg image2pipe 中读取一帧，避免额外的单调用方读取器类。
     */
    private byte[] readNextJpeg(InputStream inputStream) throws IOException {
        ByteArrayOutputStream frame = null;
        int previous = -1;
        int current;
        while ((current = inputStream.read()) != -1) {
            if (frame == null) {
                if (previous == MARKER_PREFIX && current == JPEG_START_MARKER) {
                    frame = new ByteArrayOutputStream();
                    frame.write(MARKER_PREFIX);
                    frame.write(JPEG_START_MARKER);
                }
            } else {
                frame.write(current);
                if (frame.size() > MAX_FRAME_BYTES) {
                    throw new IOException("MJPEG frame exceeds " + MAX_FRAME_BYTES + " bytes");
                }
                if (previous == MARKER_PREFIX && current == JPEG_END_MARKER) {
                    return frame.toByteArray();
                }
            }
            previous = current;
        }
        if (frame != null) {
            throw new IOException("incomplete JPEG frame from FFmpeg output");
        }
        return null;
    }

    private void acquirePermit() {
        try {
            FFMPEG_PERMITS.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw analysisError("interrupted while waiting for FFmpeg frame extraction", e);
        }
    }

    private StreamMoveException analysisError(String message, Throwable cause) {
        if (cause == null) {
            return new StreamMoveException(ErrorCode.HIGHLIGHT_ANALYSIS_ERROR, message);
        }
        return new StreamMoveException(ErrorCode.HIGHLIGHT_ANALYSIS_ERROR, message, cause);
    }

    @FunctionalInterface
    public interface FrameConsumer {
        void accept(InMemoryVideoFrame frame);
    }
}
