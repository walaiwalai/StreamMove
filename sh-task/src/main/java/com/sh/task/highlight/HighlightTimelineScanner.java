package com.sh.task.highlight;

import java.util.stream.Collectors;
import com.sh.common.delivery.HighlightGame;
import com.sh.task.model.GameFrameDetection;
import com.sh.task.model.HighlightEvidence.Frame;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import com.alibaba.fastjson.JSONObject;
import org.apache.commons.io.FileUtils;
import java.nio.charset.StandardCharsets;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.task.highlight.analysis.SeiMediaClock;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.sh.task.model.HighlightProcessContext;
import com.sh.task.model.InMemoryVideoFrame;
import com.sh.task.service.StreamDetectClient;
import com.sh.common.utils.FileStoreUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按真实关键帧时间分桶，只缓存实际观察。游戏接口按任务选择，跨帧解释留给各游戏规则。
 */
@Component
@Slf4j
public class HighlightTimelineScanner {
    private static final int CACHE_VERSION = 6;
    private static final int SAMPLE_INTERVAL_SECONDS = 4;
    private static final int LOL_SAMPLES_PER_PART = 10;
    private static final int OCR_WORKER_COUNT = 2;
    private static final int FRAME_QUEUE_CAPACITY = 8;
    private static final int PROGRESS_INTERVAL_SECONDS = 300;
    private static final int PROCESS_TIMEOUT_PADDING_SECONDS = 300;
    private static final int WORKER_FINISH_TIMEOUT_SECONDS = 120;
    private static final InMemoryVideoFrame END_OF_STREAM =
            new InMemoryVideoFrame(0, new byte[]{0});

    @Resource
    private FfmpegFrameExtractor frameStreamExtractor;
    @Resource
    private StreamDetectClient streamDetectClient;

    /** 每个分 P 等分取中点。已有进度、样本不足或识别失败时保留原来的整场扫描。 */
    boolean canSkipLolScan(HighlightProcessContext context, List<SeiMediaClock.Source> sources) {
        File work = context.getWorkDirectory();
        for (SeiMediaClock.Source source : sources) {
            File video = source.getVideo();
            if (source.getDuration() < LOL_SAMPLES_PER_PART || new File(work, video.getName() + ".ocr.json").exists()
                    || new File(work, video.getName() + ".ocr.partial").exists()) {
                return false;
            }
            try {
                if (!allSamplesNegative(source)) { return false; }
            } catch (RuntimeException error) {
                if (Thread.currentThread().isInterrupted()) { throw error; }
                log.warn("LOL sampling failed, continuing full scan, recording: {}, part: {}, error: {}",
                        context.getRecordPath(), video.getName(), error.getClass().getSimpleName());
                return false;
            }
        }
        return sources.size() == context.getSourceVideos().size();
    }

    /** 一帧命中就结束初筛。解码器回退到相邻帧时不把它当作一次独立的阴性样本。 */
    private boolean allSamplesNegative(SeiMediaClock.Source source) {
        for (int index = 0; index < LOL_SAMPLES_PER_PART; index++) {
            int second = (int) ((index + 0.5) * source.getDuration() / LOL_SAMPLES_PER_PART);
            InMemoryVideoFrame frame = frameStreamExtractor.extract(source.getVideo(), second, "null");
            if (frame.getTimestampSeconds() != second || streamDetectClient.hasLolChampionOrMinion(frame.getJpegData())) {
                return false;
            }
        }
        return true;
    }

    /** 固定按 4 秒分桶。复用媒体时钟已读取的时长，缓存只依赖游戏和源文件。 */
    public List<Frame> scan(HighlightProcessContext context, HighlightGame game, List<SeiMediaClock.Source> sources)
            throws IOException {
        List<Frame> timeline = new ArrayList<>();
        for (SeiMediaClock.Source source : sources) {
            File video = source.getVideo();
            File cache = new File(context.getWorkDirectory(), video.getName() + ".ocr.json");
            File partial = new File(context.getWorkDirectory(), video.getName() + ".ocr.partial");
            long size = video.length();
            long modified = video.lastModified();
            File progress = new File(partial, CACHE_VERSION + "-" + game.name() + "-" + size + "-" + modified);
            if (Files.isSymbolicLink(partial.toPath()) || Files.isSymbolicLink(progress.toPath())) {
                throw new IOException("Unexpected link in OCR progress path: " + progress);
            }
            JSONObject saved = cache.isFile() ? JSON.parseObject(FileUtils.readFileToString(cache, StandardCharsets.UTF_8)) : null;
            if (saved != null && saved.getIntValue("version") == CACHE_VERSION
                    && game.name().equals(saved.getString("game")) && saved.getLongValue("size") == size
                    && saved.getLongValue("modified") == modified) {
                for (Object row : saved.getJSONArray("frames")) {
                    JSONObject sample = (JSONObject) row;
                    timeline.add(new Frame(sample.getDoubleValue("pts"), video.getName(),
                            GameFrameDetection.parse(game, sample.getString("detection"))));
                }
            } else {
                List<Frame> frames = recognizeFrames(video, source.getDuration(), game, progress);
                if (video.length() != size || video.lastModified() != modified) {
                    throw new IOException("Recording changed during OCR: " + video);
                }
                frames.sort(Comparator.comparingDouble(Frame::getPts));
                JSONObject report = new JSONObject(true);
                report.put("version", CACHE_VERSION);
                report.put("game", game.name());
                report.put("size", size);
                report.put("modified", modified);
                report.put("frames", frames.stream().map(HighlightTimelineScanner::sample).collect(Collectors.toList()));
                FileStoreUtil.saveAtomically(cache, report);
                timeline.addAll(frames);
            }
            FileUtils.deleteDirectory(partial);
        }
        return timeline;
    }

    /** 单帧进度与完整缓存共用同一行格式，保留游戏协议要求的空字段。 */
    private static JSONObject sample(Frame frame) {
        JSONObject row = new JSONObject(true);
        row.put("pts", frame.getPts());
        row.put("detection", JSON.toJSONString(frame.getDetection(), SerializerFeature.WriteMapNullValue));
        return row;
    }

    private List<Frame> recognizeFrames(File sourceVideo, double duration, HighlightGame game, File progress) {
        BlockingQueue<InMemoryVideoFrame> frameQueue =
                new ArrayBlockingQueue<>(FRAME_QUEUE_CAPACITY);
        Queue<Frame> recognized = new ConcurrentLinkedQueue<>();
        ThreadPoolExecutor executor = createOcrExecutor();
        List<Future<?>> workers = new ArrayList<>();
        for (int index = 0; index < OCR_WORKER_COUNT; index++) {
            workers.add(executor.submit(() -> {
                consumeFrames(sourceVideo, frameQueue, recognized, game, progress);
                return null;
            }));
        }

        try {
            try {
                long timeout = Math.max(
                        PROCESS_TIMEOUT_PADDING_SECONDS,
                        (long) Math.ceil(duration) + PROCESS_TIMEOUT_PADDING_SECONDS);
                int count = frameStreamExtractor.streamKeyFrames(
                        sourceVideo, SAMPLE_INTERVAL_SECONDS, "null", timeout,
                        frame -> enqueueFrame(sourceVideo, frameQueue, workers, frame));
                log.info("highlight frame stream completed, video: {}, frames: {}",
                        sourceVideo.getName(), count);
            } finally {
                signalEndOfStream(frameQueue, workers);
            }
            awaitWorkers(workers, sourceVideo);
            return new ArrayList<>(recognized);
        } finally {
            executor.shutdownNow();
        }
    }

    /** 两个线程可能乱序完成，按本次实际抽出的 PTS 独立恢复，避免越过失败帧。 */
    private void consumeFrames(File sourceVideo,
                               BlockingQueue<InMemoryVideoFrame> frameQueue,
                               Queue<Frame> recognized, HighlightGame game, File progress) throws IOException {
        while (true) {
            InMemoryVideoFrame frame = takeFrame(sourceVideo, frameQueue);
            if (frame == END_OF_STREAM) {
                return;
            }
            double pts = frame.getTimestampSeconds();
            File checkpoint = new File(progress, pts + ".json");
            GameFrameDetection saved = readCheckpoint(checkpoint, pts, game);
            if (saved != null) {
                recognized.add(new Frame(pts, sourceVideo.getName(), saved));
                continue;
            }
            GameFrameDetection detection = streamDetectClient.detectFrames(game, Collections.singletonList(frame.getJpegData())).get(0);
            Frame result = new Frame(pts, sourceVideo.getName(), detection);
            FileStoreUtil.saveAtomically(checkpoint, sample(result));
            recognized.add(result);
        }
    }

    /** 缺失或损坏的单帧只重识别该帧，磁盘读写失败仍向上抛出。 */
    private GameFrameDetection readCheckpoint(File checkpoint, double pts, HighlightGame game) throws IOException {
        if (!Files.isRegularFile(checkpoint.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            JSONObject row = JSON.parseObject(FileUtils.readFileToString(checkpoint, StandardCharsets.UTF_8));
            if (row != null && Double.valueOf(pts).equals(row.getDouble("pts"))) {
                return GameFrameDetection.parse(game, row.getString("detection"));
            }
        } catch (JSONException | IllegalArgumentException error) {
            log.warn("Invalid OCR checkpoint, retrying frame: {}", checkpoint, error);
        }
        return null;
    }

    private ThreadPoolExecutor createOcrExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> new Thread(
                runnable, "highlight-ocr-worker-" + sequence.incrementAndGet());
        return new ThreadPoolExecutor(
                OCR_WORKER_COUNT, OCR_WORKER_COUNT, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(OCR_WORKER_COUNT),
                threadFactory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    private void enqueueFrame(File sourceVideo,
                              BlockingQueue<InMemoryVideoFrame> frameQueue,
                              List<Future<?>> workers,
                              InMemoryVideoFrame frame) {
        try {
            while (!frameQueue.offer(frame, 5, TimeUnit.SECONDS)) {
                assertWorkersHealthy(workers, sourceVideo);
            }
            int second = (int) frame.getTimestampSeconds();
            if (second > 0 && second % PROGRESS_INTERVAL_SECONDS == 0) {
                log.info("highlight scan progress, video: {}, second: {}",
                        sourceVideo.getName(), second);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw analysisError("interrupted while queuing frame: " + sourceVideo, e);
        }
    }

    private InMemoryVideoFrame takeFrame(File sourceVideo,
                                         BlockingQueue<InMemoryVideoFrame> frameQueue) {
        try {
            return frameQueue.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw analysisError("interrupted while waiting for OCR frame: " + sourceVideo, e);
        }
    }

    private void signalEndOfStream(BlockingQueue<InMemoryVideoFrame> frameQueue,
                                   List<Future<?>> workers) {
        for (int index = 0; index < OCR_WORKER_COUNT; index++) {
            try {
                while (!frameQueue.offer(END_OF_STREAM, 5, TimeUnit.SECONDS)) {
                    assertWorkersHealthy(workers, null);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw analysisError("interrupted while closing OCR frame queue", e);
            }
        }
    }

    private void assertWorkersHealthy(List<Future<?>> workers, File sourceVideo) {
        for (Future<?> worker : workers) {
            if (!worker.isDone()) {
                continue;
            }
            try {
                worker.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw analysisError("interrupted while checking OCR workers", e);
            } catch (ExecutionException e) {
                throw analysisError("OCR worker failed for video: " + sourceVideo, e.getCause());
            }
        }
    }

    private void awaitWorkers(List<Future<?>> workers, File sourceVideo) {
        for (Future<?> worker : workers) {
            try {
                worker.get(WORKER_FINISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw analysisError("interrupted while waiting for OCR workers: " + sourceVideo, e);
            } catch (ExecutionException e) {
                throw analysisError("OCR worker failed for video: " + sourceVideo, e.getCause());
            } catch (TimeoutException e) {
                throw analysisError("OCR worker timeout for video: " + sourceVideo, e);
            }
        }
    }

    private StreamMoveException analysisError(String message, Throwable cause) {
        return new StreamMoveException(ErrorCode.HIGHLIGHT_ANALYSIS_ERROR, message, cause);
    }

}
