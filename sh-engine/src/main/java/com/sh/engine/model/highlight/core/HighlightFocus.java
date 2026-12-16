package com.sh.engine.model.highlight.core;

import com.sh.engine.model.highlight.core.HighlightClipReview.Decision;
import com.sh.engine.model.highlight.core.HighlightClipReview.Kind;
import com.sh.engine.model.highlight.core.HighlightEvidence.ChatLine;
import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.model.highlight.core.HighlightEvidence.LifeObservation;
import com.sh.engine.model.highlight.core.HighlightEvidence.SpeechEvidence;
import lombok.Getter;

import java.util.*;
import java.util.regex.Pattern;

/** 已核实的看点。剪辑保护连续过程，标题审核仍须核对原始证据。 */
@Getter
public final class HighlightFocus {
    private static final int REACTION_SECONDS = 20;
    private static final int MIN_REPEATS = 8;
    private static final int SURGE_FACTOR = 4;
    private static final int RESULT_SECONDS = 12;
    private static final int MAX_QUOTE_LENGTH = 14;
    private static final Pattern CHANT = Pattern.compile("([0-9A-Za-z])\\1{2,}");
    private final double from;
    private final double to;
    private final String evidenceId;

    private HighlightFocus(double from, double to, String evidenceId) {
        if (!Double.isFinite(from) || !Double.isFinite(to) || from < 0 || to <= from) {
            throw new IllegalArgumentException("Invalid highlight focus interval");
        }
        this.from = from;
        this.to = to;
        this.evidenceId = evidenceId;
    }

    /** 在切分动作窗口前统计前后同长窗口的观众反应。只保留重复字符，不延长视频或认领播报。 */
    public static void observeReactions(HighlightEvidence evidence) {
        for (Event notice : evidence.getEvents()) {
            if (notice.getComboSize() == null) { continue; }
            double time = notice.getFirstSeen();
            if (evidence.confirmedCombo(time, time) != notice.getComboSize()) { continue; }
            boolean interrupted = evidence.getEvents().stream().anyMatch(event -> "boundary".equals(event.getKind())
                    && Math.abs(event.getFirstSeen() - time) < REACTION_SECONDS);
            if (!interrupted) { notice.setAudienceReaction(reaction(evidence.getChat(), time)); }
        }
    }

    /** 同一字符的不同长度串合并。常态刷屏和无明显主导的反馈不用于标题。 */
    private static String reaction(List<ChatLine> chat, double time) {
        Map<String, Integer> before = new HashMap<>(), after = new HashMap<>();
        for (ChatLine line : chat) {
            double delay = line.getSecond() - time;
            if (delay < -REACTION_SECONDS || delay >= REACTION_SECONDS || line.getText() == null) { continue; }
            String text = line.getText().trim();
            if (!CHANT.matcher(text).matches()) { continue; }
            (delay < 0 ? before : after).merge(text.substring(0, 3), 1, Integer::sum);
        }
        int best = MIN_REPEATS - 1;
        String dominant = null;
        for (Map.Entry<String, Integer> entry : after.entrySet()) {
            int count = entry.getValue();
            if (count < best || count < SURGE_FACTOR * (before.getOrDefault(entry.getKey(), 0) + 1)) { continue; }
            dominant = count == best ? null : entry.getKey();
            best = count;
        }
        return dominant;
    }

    /** 仅从已接受动作选取一个可交叉验证的关系。普通画面仍按核心帧审核。 */
    static Optional<HighlightFocus> find(HighlightClipReview clip) {
        if (!clip.isAccepted() || clip.isDialogueDriven()) { return Optional.empty(); }
        Decision decision = clip.getDecision();
        HighlightEvidence evidence = clip.outputEvidence();
        if (decision.getKind() == Kind.COMIC_MOMENT) { return settlement(clip, decision); }
        int kills = evidence.getObservedSelfKills();
        for (Event event : evidence.getEvents()) {
            Integer alive = event.getEnemyAliveBefore();
            if (event.isEligibleSelf() && alive != null && kills == alive + 1 && event.getLastAbsent() >= clip.getStart()
                    && event.getFirstSeen() < clip.getEnd()) {
                return Optional.of(new HighlightFocus(event.getLastAbsent(), event.getFirstSeen(),
                        decision.getCoreEvidenceId()));
            }
            if (event.getAudienceReaction() != null && event.getComboSize() != null && clip.headlineKeyword().equals(event.getTarget())
                    && evidence.confirmedCombo(event.getFirstSeen(), event.getFirstSeen()) == event.getComboSize()) {
                return Optional.of(new HighlightFocus(clip.getStart(), clip.getEnd(), decision.getCoreEvidenceId()));
            }
        }
        return defuse(clip);
    }

    /** 只描述同回合可核实的接力，或本人开始拆包时的血量和本队获胜结果。 */
    private static Optional<HighlightFocus> defuse(HighlightClipReview clip) {
        Event first = null;
        Event second = null;
        for (Event event : clip.getEvidence().getEvents()) {
            if (event.getFirstSeen() < clip.getStart()) { continue; }
            if ("boundary".equals(event.getKind())) { break; }
            if ("defusing".equals(event.getKind())) {
                if (first == null && event.isEligibleSelf() && event.getFirstSeen() <= clip.getEnd()) { first = event; }
                if (first != null && "teammate".equals(event.getActor())) { second = event; }
            }
            if (first == null || !"round_result".equals(event.getKind()) || !event.isOutcome()
                    || first.getSegment() != event.getSegment() || first.getFirstSeen() >= event.getFirstSeen()) { continue; }
            double end = Math.min(clip.getEvidence().getContextEnd(), event.getFirstSeen() + 1);
            String id = clip.getDecision().getCoreEvidenceId();
            if (second != null && second.getSegment() == first.getSegment()
                    && first.getFirstSeen() < second.getFirstSeen() && second.getFirstSeen() < event.getFirstSeen()) {
                return Optional.of(new HighlightFocus(first.getFirstSeen(), end, id));
            }
            if (!"获胜".equals(event.getText()) || event.getFirstSeen() > clip.getEnd()) { continue; }
            for (LifeObservation row : clip.getEvidence().getLifeObservations()) {
                if (row.getPts() != first.getFirstSeen() || !row.isLowHealth()) { continue; }
                return Optional.of(new HighlightFocus(clip.getStart(), end, id));
            }
        }
        return Optional.empty();
    }

    /** 只使用审片明确引用的完整原话与随后出现的结算，不能将事后评论移到动作前。 */
    private static Optional<HighlightFocus> settlement(HighlightClipReview clip, Decision decision) {
        HighlightClipReview.ComicBasis basis = decision.getAction().getComicBasis();
        if (basis.getRelation() != HighlightClipReview.ComicRelation.SPEECH_THEN_EVENT) { return Optional.empty(); }
        HighlightEvidence evidence = clip.getEvidence();
        double payoff = clip.getInputIndex().get(basis.getPayoffId()).getPts();
        for (Event result : evidence.getEvents()) {
            if (!"session_result".equals(result.getKind()) || result.getEliminationReason() == null || result.getFirstSeen() < clip.getStart()
                    || result.getFirstSeen() > clip.getEnd() + RESULT_SECONDS
                    || Math.abs(payoff - result.getFirstSeen()) > RESULT_SECONDS) { continue; }
            // 审片直接引用的结算帧与原话已成对，只有从邻近帧推断关联时才需要额外限制距离。
            boolean cited = Double.compare(payoff, result.getFirstSeen()) == 0;
            for (SpeechEvidence line : evidence.getSpeechEvidence()) {
                if (!basis.getSetupId().equals(line.getId()) || line.getStart() < clip.getStart() || line.getEnd() > result.getFirstSeen()
                        || !cited && result.getFirstSeen() - line.getEnd() > RESULT_SECONDS
                        || line.getText() == null || line.getText().trim().isEmpty() || line.getText().length() > MAX_QUOTE_LENGTH) {
                    continue;
                }
                boolean crossed = evidence.getEvents().stream().anyMatch(event -> "boundary".equals(event.getKind())
                        && event.getFirstSeen() > line.getStart() && event.getFirstSeen() < result.getFirstSeen());
                if (crossed || evidence.getBlockedIntervals().stream().anyMatch(block ->
                        block.getStart() < result.getFirstSeen() && block.getEnd() > line.getStart())) { continue; }
                return Optional.of(new HighlightFocus(line.getStart(),
                        Math.min(evidence.getContextEnd(), result.getFirstSeen() + 1), line.getId()));
            }
        }
        return Optional.empty();
    }
}
