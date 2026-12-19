package com.sh.engine.model.highlight.core;

import com.sh.engine.model.highlight.VideoInterval;
import com.sh.engine.model.highlight.core.HighlightClipReview.ImageEvidence;
import com.sh.engine.model.highlight.core.HighlightClipReview.OutputRange;
import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.model.highlight.core.HighlightEvidence.SpeechEvidence;
import java.io.IOException;
import java.util.*;

/** 同一场景的有序剪辑区间及不可删去的过程证据；不执行媒体或模型调用。 */
public final class HighlightEditPlan {
    public static final int MAX_RANGES = 4;
    private static final double EPSILON = .000001;
    private static final double PROCESS_MARGIN_SECONDS = 1;
    private static final double DAMAGE_CONTEXT_SECONDS = 6;
    private static final double MAX_DAMAGE_OBSERVATION_GAP_SECONDS = 6;
    final HighlightClipReview original;
    private final List<OutputRange> ranges = new ArrayList<>();

    /** 持久计划必须原样满足完整性，不在恢复时修补或改写。 */
    HighlightEditPlan(HighlightClipReview original, List<? extends VideoInterval> proposed) throws IOException {
        this(original, proposed, BoundaryPolicy.REQUIRE_COMPLETE);
    }

    /** 新提案允许补齐相交窗口的采样误差；整段漏掉的独立过程仍拒绝。 */
    public static HighlightClipReview complete(HighlightClipReview original, List<? extends VideoInterval> proposed) throws IOException {
        return new HighlightClipReview(new HighlightEditPlan(original, proposed, BoundaryPolicy.EXTEND_INTERSECTING));
    }

    /** 区间只能来自原场景，合并后核对完整语句、动作图片和观测事件。 */
    private HighlightEditPlan(HighlightClipReview original, List<? extends VideoInterval> proposed, BoundaryPolicy policy) throws IOException {
        if (!original.isAccepted() || original.isDialogueDriven() || proposed == null
                || proposed.isEmpty() || proposed.size() > MAX_RANGES) {
            throw new IOException("Invalid visual edit plan cardinality or source");
        }
        this.original = original;
        double previousStart = -1;
        for (VideoInterval interval : proposed) {
            if (interval == null || !original.getSource().equals(interval.getFromVideo())) {
                throw new IOException("Visual edit plan crossed source media");
            }
            double from = interval.getSecondFromVideoStart(), to = interval.getSecondToVideoEnd();
            if (!Double.isFinite(from) || !Double.isFinite(to) || from >= to || from < previousStart
                    || from < original.getEvidence().getContextStart() - EPSILON
                    || to > original.getEvidence().getContextEnd() + EPSILON) {
                throw new IOException("Visual edit plan has invalid scope or chronology");
            }
            previousStart = from;
            ranges.add(new OutputRange(from, to));
        }
        List<VideoInterval> required = requiredIntervals(original);
        if (policy == BoundaryPolicy.EXTEND_INTERSECTING) { completeBoundaries(required); }
        mergeRanges();
        validatePerspective();
        validateRequiredEvidence(required);
    }

    /** 只延展已经选中的连续段，不借补边界重新选择完全漏掉的过程。 */
    private void completeBoundaries(List<VideoInterval> required) {
        for (VideoInterval window : required) {
            double from = window.getSecondFromVideoStart(), to = window.getSecondToVideoEnd();
            for (int index = 0; index < ranges.size(); index++) {
                OutputRange range = ranges.get(index);
                if (range.end < from || range.start > to) { continue; }
                ranges.set(index, new OutputRange(Math.min(range.start, from), Math.max(range.end, to)));
                break;
            }
        }
    }

    /** 补边界后可能连接相邻段，统一归并为按源 PTS 有序的连续区间。 */
    private void mergeRanges() {
        ranges.sort(Comparator.comparingDouble(range -> range.start));
        int index = 1;
        while (index < ranges.size()) {
            OutputRange before = ranges.get(index - 1), next = ranges.get(index);
            if (before.end < next.start) { index++; continue; }
            ranges.set(index - 1, new OutputRange(before.start, Math.max(before.end, next.end)));
            ranges.remove(index);
        }
    }

    /** 验证后的区间不可变，直接交给审片结果。 */
    List<OutputRange> intervals() {
        return Collections.unmodifiableList(ranges);
    }

    /** 补齐交手前画面不能把观战区间重新加入本人操作。 */
    private void validatePerspective() throws IOException {
        if (original.getDecision().getKind() == HighlightClipReview.Kind.COMIC_MOMENT) { return; }
        for (HighlightEvidence.BlockedInterval blocked : original.getEvidence().getBlockedIntervals()) {
            for (OutputRange range : ranges) {
                if (range.start < blocked.getEnd() && range.end > blocked.getStart()) {
                    throw new IOException("Visual edit plan crossed excluded perspective");
                }
            }
        }
    }

    /** 战斗片段只在原动作所在的连续本人视角内补前后余量，笑点仍可保留观战反应。 */
    public static VideoInterval editingBounds(HighlightClipReview clip) {
        HighlightEvidence evidence = clip.getEvidence();
        double from = evidence.getContextStart(), to = evidence.getContextEnd();
        if (clip.getDecision().getKind() != HighlightClipReview.Kind.COMIC_MOMENT) {
            for (HighlightEvidence.BlockedInterval blocked : evidence.getBlockedIntervals()) {
                if (blocked.getEnd() <= clip.getStart()) { from = Math.max(from, blocked.getEnd()); }
                if (blocked.getStart() >= clip.getEnd()) { to = Math.min(to, blocked.getStart()); }
            }
        }
        return new VideoInterval(clip.getSource(), from, to);
    }

    /** 生成模型与领域校验共用的受保护窗口；点窗口只表示必需图片，不用于媒体截取。 */
    public static List<VideoInterval> requiredIntervals(HighlightClipReview original) throws IOException {
        VideoInterval bounds = editingBounds(original);
        List<VideoInterval> result = new ArrayList<>();
        Set<ImageEvidence> images = new LinkedHashSet<>(original.keyImages());
        for (String id : original.getDecision().getAction().getEvidenceIds()) {
            images.add(original.getInputIndex().get(id));
        }
        for (ImageEvidence image : images) { result.add(new VideoInterval(original.getSource(), image.getPts(), image.getPts())); }
        List<String> speechIds = original.getDecision().getAction().getSpeechEvidenceIds();
        for (SpeechEvidence line : original.getEvidence().getSpeechEvidence()) {
            if (speechIds != null && speechIds.contains(line.getId())) {
                result.add(new VideoInterval(original.getSource(), line.getStart(), line.getEnd()));
            }
        }
        for (Event event : original.getEvidence().getEvents()) {
            if (event.getFirstSeen() < original.getStart() || event.getFirstSeen() > original.getEnd()) { continue; }
            // 保留主体未明播报的出手窗口，但不因此认领本人战果。
            if (event.isChange() || "self".equals(event.getActor())
                    || "unknown".equals(event.getActor()) && Boolean.TRUE.equals(event.getEligible())) {
                double onset = event.getLastAbsent() < event.getFirstSeen()
                        ? event.getLastAbsent() - PROCESS_MARGIN_SECONDS : event.getFirstSeen() - 3;
                double end = event.isOutcome() || event.getComboSize() != null ? event.getLastSeen() : event.getFirstSeen();
                if (event.getCombat() != null && original.getDecision().getKind() != HighlightClipReview.Kind.COMIC_MOMENT) {
                    onset = Math.min(onset, event.getCombat().lead());
                    end = Math.max(end, event.resultAt());
                }
                if ("defusing".equals(event.getKind()) && event.isEligibleSelf()) {
                    // 本人开始拆包后，保留同回合结果，不能按最后一个击杀裁断。
                    end = original.getEvidence().getEvents().stream().filter(row -> "round_result".equals(row.getKind())
                            && row.getSegment() == event.getSegment() && row.getFirstSeen() >= event.getFirstSeen())
                            .mapToDouble(Event::getFirstSeen).min().orElse(end);
                }
                result.add(new VideoInterval(original.getSource(), Math.max(bounds.getSecondFromVideoStart(), onset),
                        Math.min(bounds.getSecondToVideoEnd(), end + PROCESS_MARGIN_SECONDS)));
            }
        }
        HighlightFocus focus = original.getFocus();
        if (focus != null) {
            result.add(new VideoInterval(original.getSource(), focus.getFrom(), focus.getTo()));
        }
        appendDamageIntervals(original, result, bounds.getSecondFromVideoStart());
        return Collections.unmodifiableList(result);
    }

    /** 没有战果的受击同样属于动作过程，连续生命观测提供前置交手及结果余量。 */
    private static void appendDamageIntervals(HighlightClipReview original, List<VideoInterval> result, double earliest) {
        HighlightEvidence.LifeObservation previous = null;
        List<HighlightEvidence.LifeObservation> observations = new ArrayList<>(original.getEvidence().getLifeObservations());
        observations.sort(Comparator.comparingDouble(HighlightEvidence.LifeObservation::getPts));
        for (HighlightEvidence.LifeObservation current : observations) {
            if (current.getHealth() == null) { continue; }
            boolean nearby = previous != null && current.getPts() - previous.getPts() <= MAX_DAMAGE_OBSERVATION_GAP_SECONDS;
            if (nearby && (current.getHealth() < previous.getHealth() || current.isDead())
                    && current.getPts() >= original.getStart() && current.getPts() <= original.getEnd()) {
                result.add(new VideoInterval(original.getSource(),
                        Math.max(earliest, current.getPts() - DAMAGE_CONTEXT_SECONDS),
                        Math.min(original.getEnd(), current.getPts() + PROCESS_MARGIN_SECONDS)));
            }
            previous = current;
        }
    }

    /** 必需图像、完整原句、事件窗口与生命变化使用同一来源，不能由模型覆盖。 */
    private void validateRequiredEvidence(List<VideoInterval> required) throws IOException {
        for (VideoInterval window : required) {
            requireCovered(window.getSecondFromVideoStart(), window.getSecondToVideoEnd());
        }
    }

    /** 必需过程必须落在同一连续区间内，不能在句中或观测窗口内跳剪。 */
    private void requireCovered(double from, double to) throws IOException {
        for (OutputRange range : ranges) {
            if (from >= range.start - EPSILON && to <= range.end + EPSILON) { return; }
        }
        throw new IOException("Visual edit plan omitted complete source evidence, from: " + from + ", to: " + to);
    }
    private enum BoundaryPolicy { REQUIRE_COMPLETE, EXTEND_INTERSECTING }
}
