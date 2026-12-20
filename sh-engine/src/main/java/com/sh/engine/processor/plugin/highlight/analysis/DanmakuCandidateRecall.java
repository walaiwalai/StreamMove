package com.sh.engine.processor.plugin.highlight.analysis;

import lombok.AllArgsConstructor;
import java.util.Map;
import java.util.HashMap;
import java.text.Normalizer;
import java.util.Locale;
import lombok.Getter;
import com.sh.engine.model.highlight.core.HighlightEvidence.ChatLine;
import com.sh.engine.model.highlight.core.HighlightEvidence.ChatTimeBasis;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/** 只负责本地弹幕校验、时钟映射与有界候选召回，不执行下载、模型调用或发布。 */
@Slf4j
public final class DanmakuCandidateRecall {
    private static final long MAX_DANMAKU_BYTES = 100L * 1024 * 1024;
    private static final int BUCKET_SECONDS = 10;
    public static final int STRONG_REACTION = 24;
    private static final int RECORDER_CLOSE_TAIL_SECONDS = 60;
    private static final int SESSION_MATCH_TOLERANCE_MILLIS = 1000;

    private DanmakuCandidateRecall() {}

    /** 只读一次整场弹幕。即使没有可靠时钟，也要读完并校验行结构，避免对时失败掩盖文件错误。 */
    public static List<ChatLine> read(File file, List<SeiMediaClock.Source> sources, Long sessionStart) throws IOException {
        if (!file.isFile() || Files.size(file.toPath()) > MAX_DANMAKU_BYTES) {
            throw new IOException("Invalid danmaku text size or file: " + file);
        }
        DateTimeException clockError = null;
        if (sessionStart == null && sources.stream().allMatch(source -> source.getAnchors().isEmpty())) {
            clockError = new DateTimeException("Recording session identity is unavailable for chat binding");
        }
        double duration = sources.stream().mapToDouble(SeiMediaClock.Source::getDuration).sum();
        List<ChatLine> rows = new ArrayList<>();
        int count = 0;
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) { continue; }
                count++;
                String[] fields = line.split("__SEP__", 4);
                if (fields.length != 4) { throw new IOException("Invalid recorder danmaku row"); }
                if (clockError != null) { continue; }
                Double time;
                try {
                    time = timestamp(fields, sources, sessionStart, duration);
                } catch (DateTimeException error) {
                    clockError = error;
                    continue;
                }
                if (time == null) { continue; }
                ChatLine row = new ChatLine();
                row.setTimeBasis(sessionStart == null ? ChatTimeBasis.SEI : ChatTimeBasis.RECORDER_RELATIVE);
                row.setSecond(time);
                row.setText(fields[2]);
                rows.add(row);
            }
        }
        if (clockError != null) { throw new IOException(clockError); }
        if (sessionStart == null && count > 0 && rows.isEmpty()) {
            throw new IOException(new DateTimeException("No danmaku row maps to a reliable media clock interval"));
        }
        log.info("Danmaku clock coverage, file: {}, rows: {}, mapped: {}", file, count, rows.size());
        return rows;
    }

    /** 优先使用 SEI；录制相对时间允许延迟关闭，但错场或非法时间必须拒绝。 */
    private static Double timestamp(String[] fields, List<SeiMediaClock.Source> sources, Long session, double duration) {
        double second;
        long wall;
        try {
            second = Double.parseDouble(fields[0]);
            wall = Math.multiplyExact(Long.parseLong(fields[1]), 1000L);
        } catch (NumberFormatException | ArithmeticException error) {
            throw new DateTimeException("Invalid recorder danmaku timestamp", error);
        }
        if (!Double.isFinite(second)) { throw new DateTimeException("Non-finite danmaku timestamp"); }
        if (session == null) { return locate(sources, wall); }
        if (second < 0 || second > duration + RECORDER_CLOSE_TAIL_SECONDS
                || Math.abs(wall - second * 1000 - session) > SESSION_MATCH_TOLERANCE_MILLIS) {
            throw new DateTimeException("Invalid recorder-relative timeline");
        }
        return second < duration ? second : null;
    }

    /** 不推测缺失或跨分片重复的墙钟位置。 */
    private static Double locate(List<SeiMediaClock.Source> sources, long wall) {
        double offset = 0;
        Double time = null;
        for (SeiMediaClock.Source source : sources) {
            Double local = source.locate(wall);
            if (local != null && time != null) { return null; }
            if (local != null) { time = offset + local; }
            offset += source.getDuration();
        }
        return time;
    }

    /** 每段独立建立背景。空桶参与中位数，断流区间不作为零热度样本。 */
    public static List<Peak> peaks(List<ChatLine> rows, double start, double end) {
        int[] counts = new int[(int) Math.ceil((end - start) / BUCKET_SECONDS)];
        Map<Integer, Map<String, Integer>> buckets = new HashMap<>();
        for (ChatLine row : rows) {
            if (row.getSecond() < start || row.getSecond() >= end || row.getText() == null) { continue; }
            String key = Normalizer.normalize(row.getText(), Normalizer.Form.NFKC)
                    .toLowerCase(Locale.ROOT).replaceAll("(?U)\\s+", "");
            if (key.isEmpty()) { continue; }
            int index = (int) ((row.getSecond() - start) / BUCKET_SECONDS);
            Map<String, Integer> texts = buckets.computeIfAbsent(index, ignored -> new HashMap<>());
            if (texts.merge(key, 1, Integer::sum) <= 3) { counts[index]++; }
        }
        List<Peak> result = new ArrayList<>();
        for (int index = 0; index < counts.length; index++) {
            if (buckets.getOrDefault(index, Collections.emptyMap()).size() < 3) { continue; }
            int[] history = Arrays.copyOfRange(counts, Math.max(0, index - 12), Math.max(0, index - 2));
            Arrays.sort(history);
            double median = history.length == 0 ? 0
                    : (history[(history.length - 1) / 2] + history[history.length / 2]) / 2.0;
            double excess = Math.max(0, counts[index] - median);
            int score = (int) Math.round(40 * excess / (excess + Math.max(6, median)));
            if (score > 0) { result.add(new Peak(start + index * BUCKET_SECONDS + 5, score)); }
        }
        return result;
    }

    @Getter
    @AllArgsConstructor
    public static final class Peak {
        private final double second;
        private final int score;
    }
}
