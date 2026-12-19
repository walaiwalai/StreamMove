package com.sh.engine.model.highlight.core;

import com.alibaba.fastjson.annotation.JSONField;
import com.sh.engine.model.highlight.VideoInterval;
import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import lombok.*;
import java.io.*;
import java.util.*;

/** 单段审片的输入、证据约束和输出区间；不执行模型、文件或媒体调用。 */
@Getter
public final class HighlightClipReview {
    public enum Kind { MULTI_KILL, LOW_HEALTH_OUTPLAY, MECHANICAL_OUTPLAY, OBJECTIVE_PLAY, COMIC_MOMENT, ORDINARY, UNCERTAIN }
    public enum ActionType { CHAIN_KILLS, TURN_AND_KILL, SKILL_DODGE, POSITIONING, VISUAL_REVERSAL, DIALOGUE_PAYOFF }
    public enum ComicRelation { SPEECH_THEN_EVENT, EVENT_THEN_REACTION, DIALOGUE_EXCHANGE, VISUAL_INCONGRUITY }
    private static final double PTS_COMPARISON_EPSILON = .000001;
    private static final double RESULT_TAIL_SECONDS = 1;
    private static final double HEALTH_LOOKBACK_SECONDS = 6;
    private static final int MIN_MULTI_KILLS = 2;
    private static final int MIN_ACTION_EVIDENCE_IMAGES = 3;
    private static final double COMBO_IMAGE_TOLERANCE_SECONDS = 1.1;
    private static final String[] MULTI_KILL_NAMES = {"双杀", "三杀", "四杀", "五杀"};
    private final File source;
    private final String actionDirectory;
    private final Decision decision;
    private final HighlightEvidence evidence;
    private final Map<String, ImageEvidence> inputIndex;
    @Getter(AccessLevel.NONE) private final List<OutputRange> outputRanges;
    private final String outputStartEvidenceId;
    private final String outputEndEvidenceId;
    private final double start;
    private final double end;
    private final boolean accepted;
    private final String validationIssue;
    private final HighlightFocus focus;

    /** 构造后全部引用已验证；事实冲突是明确拒绝，格式或不存在编号仍作为协议错误抛出。 */
    public HighlightClipReview(File source, Decision decision, HighlightEvidence evidence,
                               Map<String, ImageEvidence> inputIndex, String actionDirectory) throws IOException {
        this.source = Objects.requireNonNull(source);
        this.decision = decision == null ? null : copy(decision);
        this.evidence = evidence;
        this.inputIndex = Collections.unmodifiableMap(new LinkedHashMap<>(inputIndex));
        this.actionDirectory = actionDirectory;
        validateDecision();
        OutputAnchors anchors = outputAnchors();
        outputRanges = outputRanges(anchors);
        start = outputRanges.isEmpty() ? 0 : outputRanges.get(0).start;
        end = outputRanges.isEmpty() ? 0 : outputRanges.get(outputRanges.size() - 1).end;
        List<String> dialogueImages = isDialogueDriven() ? dialogueImageIds() : Collections.emptyList();
        outputStartEvidenceId = isDialogueDriven() ? (dialogueImages.isEmpty() ? null : dialogueImages.get(0)) : anchors.start;
        outputEndEvidenceId = isDialogueDriven() ? (dialogueImages.isEmpty() ? null : dialogueImages.get(dialogueImages.size() - 1)) : anchors.end;
        validationIssue = this.decision.isHighlight() ? eligibilityIssue() : "model_rejected";
        accepted = validationIssue == null;
        if (accepted) { this.decision.grade(outputEvidence()); }
        focus = HighlightFocus.find(this).orElse(null);
    }

    /** 新计划只能删减无关过程；事实完整性由剪辑计划领域规则统一验证。 */
    public HighlightClipReview withOutputIntervals(List<? extends VideoInterval> intervals) throws IOException {
        return new HighlightClipReview(new HighlightEditPlan(this, intervals));
    }

    HighlightClipReview(HighlightEditPlan plan) {
        HighlightClipReview original = plan.original;
        source = original.source;
        actionDirectory = original.actionDirectory;
        decision = original.decision;
        evidence = original.evidence;
        inputIndex = original.inputIndex;
        outputRanges = plan.intervals();
        start = outputRanges.get(0).start;
        end = outputRanges.get(outputRanges.size() - 1).end;
        outputStartEvidenceId = original.outputStartEvidenceId;
        outputEndEvidenceId = original.outputEndEvidenceId;
        focus = original.focus;
        accepted = original.accepted;
        validationIssue = original.validationIssue;
    }

    public String getClipId() {
        return source.getName().replace(".mp4", "") + "/" + actionDirectory;
    }

    /** 可原样放入文案的核心词，不依赖模型重新复述击杀数。 */
    public String headlineKeyword() {
        if (decision.kind == Kind.COMIC_MOMENT) { return ""; }
        HighlightEvidence output = outputEvidence();
        int kills = output.getObservedSelfKills();
        ImageEvidence anchor = inputIndex.get(decision.comboEvidenceId);
        int combo = anchor == null ? 0 : output.confirmedCombo(Math.max(start, anchor.pts - COMBO_IMAGE_TOLERANCE_SECONDS),
                Math.min(end, anchor.pts + COMBO_IMAGE_TOLERANCE_SECONDS));
        // 本人专属提示须有附近画面。无署名横幅缺少显式编号时，要求连杀动作引用了本人击杀增长的同一帧。
        for (Event event : output.getEvents()) {
            if (!event.isEligibleSelf()) { continue; }
            double pts = event.getFirstSeen();
            boolean ownNotice = event.getComboSize() != null && inputIndex.values().stream().anyMatch(image ->
                    image.pts >= start && image.pts <= end && Math.abs(image.pts - pts) <= COMBO_IMAGE_TOLERANCE_SECONDS);
            boolean citedKill = event.getDeltaKills() != null && event.getDeltaKills() > 0 && "self".equals(decision.actor)
                    && decision.action != null && decision.action.type == ActionType.CHAIN_KILLS
                    && decision.action.evidenceIds.stream().map(inputIndex::get)
                            .anyMatch(image -> image != null && Math.abs(image.pts - pts) <= PTS_COMPARISON_EPSILON);
            if (ownNotice || citedKill) { combo = Math.max(combo, output.confirmedCombo(pts, pts)); }
        }
        boolean multi = decision.kind == Kind.MULTI_KILL && combo >= MIN_MULTI_KILLS && combo < MULTI_KILL_NAMES.length + MIN_MULTI_KILLS;
        if (multi) { return MULTI_KILL_NAMES[combo - MIN_MULTI_KILLS]; }
        if (kills > 1) { return kills + "次击杀"; }
        return kills == 1 ? "击杀" : "操作";
    }

    /** 已有连杀术语只能用于对应的核实战果，文案模型不能把累计击杀重新命名为连杀。 */
    public static boolean allowsComboText(String text, String keyword) {
        for (String combo : MULTI_KILL_NAMES) {
            if (text.contains(combo) && !combo.equals(keyword)) { return false; }
        }
        return true;
    }

    /** 只在已通过审核的候选间比较，避免排序时反复复制可变的模型响应。 */
    public static final Comparator<HighlightClipReview> PRIORITY = Comparator
            .comparing((HighlightClipReview row) -> row.getFocus() == null)
            .thenComparingDouble(row -> -row.decision.score)
            .thenComparingInt(row -> -row.decision.change)
            .thenComparingInt(row -> -row.decision.coherence)
            .thenComparingDouble(HighlightClipReview::getOutputDuration)
            .thenComparingDouble(row -> row.getStart() + (row.evidence.getTimelineOrigin() == null
                    ? 0 : row.evidence.getTimelineOrigin().getOffset()));

    /** 模型响应只是外部 DTO，调用方不能借其 setter 改写已验证结果。 */
    public Decision getDecision() { return copy(decision); }

    private static Decision copy(Decision source) {
        Decision value = new Decision();
        value.outcome = source.outcome;
        value.score = source.score;
        value.grades = source.grades == null ? null : source.grades.clone();
        value.change = source.change;
        value.coherence = source.coherence;
        value.actor = source.actor;
        value.kind = source.kind;
        value.reason = source.reason;
        value.comboEvidenceId = source.comboEvidenceId;
        if (source.action != null) {
            value.action = new Action();
            value.action.type = source.action.type;
            value.action.description = source.action.description;
            value.action.evidenceIds = source.action.evidenceIds == null ? null : new ArrayList<>(source.action.evidenceIds);
            value.action.speechEvidenceIds = source.action.speechEvidenceIds == null ? null : new ArrayList<>(source.action.speechEvidenceIds);
            if (source.action.comicBasis != null) {
                ComicBasis basis = source.action.comicBasis;
                value.action.comicBasis = new ComicBasis();
                value.action.comicBasis.relation = basis.relation;
                value.action.comicBasis.setupId = basis.setupId;
                value.action.comicBasis.payoffId = basis.payoffId;
                value.action.comicBasis.gameFrameId = basis.gameFrameId;
            }
        }
        value.startEvidenceId = source.startEvidenceId;
        value.coreEvidenceId = source.coreEvidenceId;
        value.endEvidenceId = source.endEvidenceId;
        value.evidenceIds = source.evidenceIds == null ? null : Collections.unmodifiableList(new ArrayList<>(source.evidenceIds));
        if (source.lifeStates != null) {
            value.lifeStates = new ArrayList<>();
            for (LifeCheck row : source.lifeStates) {
                if (row == null) { value.lifeStates.add(null); continue; }
                LifeCheck check = new LifeCheck();
                check.evidenceId = row.evidenceId;
                check.state = row.state;
                value.lifeStates.add(check);
            }
            value.lifeStates = Collections.unmodifiableList(value.lifeStates);
        }
        return value;
    }

    /** 返回独立的剪辑区间；战果与对白统一由 outputEvidence 按成片范围提取。 */
    public List<VideoInterval> getOutputIntervals() {
        List<VideoInterval> result = new ArrayList<>();
        for (OutputRange range : outputRanges) {
            result.add(new VideoInterval(source, range.start, range.end));
        }
        return Collections.unmodifiableList(result);
    }

    /** 只交付实际输出内的事实，整段补审不能把窗口外战果写入标题或比较依据。 */
    public HighlightEvidence outputEvidence() { return evidence.forIntervals(getOutputIntervals()); }

    /** 对白只由完整原句取材；未知说话人不会因画面视角被当作主播本人。 */
    public boolean isDialogueDriven() {
        return decision.isHighlight() && decision.kind == Kind.COMIC_MOMENT && decision.action != null
                && decision.action.type == ActionType.DIALOGUE_PAYOFF && decision.action.comicBasis != null
                && decision.action.comicBasis.relation == ComicRelation.DIALOGUE_EXCHANGE;
    }

    /** 预算按实际保留内容计算，中间被跳过的等待不占成片时长。 */
    public double getOutputDuration() {
        double total = 0;
        for (OutputRange range : outputRanges) { total += range.end - range.start; }
        return total;
    }

    /** 图片是本次模型实际输入过的证据，比较阶段不能只拿文字理由作结论。 */
    public List<ImageEvidence> keyImages() throws IOException {
        List<ImageEvidence> result = new ArrayList<>();
        if (isDialogueDriven()) {
            List<String> ids = dialogueImageIds();
            if (ids.isEmpty()) { return Collections.emptyList(); }
            for (int index : new int[]{0, ids.size() / 2, ids.size() - 1}) {
                ImageEvidence image = image(ids.get(index));
                if (!result.contains(image)) { result.add(image); }
            }
            return Collections.unmodifiableList(result);
        }
        for (String id : Arrays.asList(outputStartEvidenceId, decision.coreEvidenceId, outputEndEvidenceId)) {
            ImageEvidence image = image(id);
            if (!result.contains(image)) { result.add(image); }
        }
        if (accepted && decision.kind == Kind.COMIC_MOMENT) {
            for (String id : Arrays.asList(decision.action.comicBasis.setupId, decision.action.comicBasis.payoffId)) {
                ImageEvidence image = inputIndex.get(id);
                if (image != null && !result.contains(image)) { result.add(image); }
            }
        }
        return Collections.unmodifiableList(result);
    }

    /** 画面保留本组结果，对白按原始转写补齐；不改写模型判断或补造不存在的证据。 */
    private OutputAnchors outputAnchors() throws IOException {
        if (!decision.isHighlight()) { return new OutputAnchors(null, null, 0, 0); }
        if (isDialogueDriven()) { return new OutputAnchors(null, null, 0, 0); }
        String from = decision.startEvidenceId, to = decision.endEvidenceId;
        double requiredStart = image(from).pts, requiredEnd = image(to).pts;
        double firstOwn = Double.POSITIVE_INFINITY;
        Event defusing = null;
        if (decision.kind != Kind.COMIC_MOMENT) {
            for (Event event : evidence.getEvents()) {
                if (!event.isEligibleSelf()) { continue; }
                if ("defusing".equals(event.getKind())) { defusing = event; }
                firstOwn = Math.min(firstOwn, event.getFirstSeen());
                requiredStart = Math.min(requiredStart, Math.max(evidence.getContextStart(), event.getLastAbsent()));
                if (event.getCombat() != null) {
                    requiredStart = Math.min(requiredStart, event.getCombat().lead());
                }
                requiredEnd = Math.max(requiredEnd, event.resultAt());
            }
            for (Event event : evidence.getEvents()) {
                if (defusing != null && "round_result".equals(event.getKind()) && event.getSegment() == defusing.getSegment()) {
                    requiredEnd = Math.max(requiredEnd, event.getFirstSeen());
                }
                if ("self".equals(event.getActor()) && event.getDeltaDeaths() != null && event.getDeltaDeaths() > 0
                        && event.getFirstSeen() >= image(decision.startEvidenceId).pts
                        && (firstOwn == Double.POSITIVE_INFINITY || event.getFirstSeen() >= firstOwn)) {
                    requiredEnd = Math.max(requiredEnd, event.getFirstSeen());
                }
            }
            // 交手余量可能越过实际首末帧，此时取最外侧可用图片，避免退回模型给出的中段锚点。
            if (evidence.getEvents().stream().anyMatch(event -> event.getCombat() != null)) {
                DoubleSummaryStatistics available = inputIndex.values().stream().mapToDouble(ImageEvidence::getPts)
                        .filter(pts -> pts >= evidence.getContextStart() && pts <= evidence.getContextEnd()).summaryStatistics();
                requiredStart = Math.max(requiredStart, available.getMin());
                requiredEnd = Math.min(requiredEnd, available.getMax());
            }
        }
        double before = Double.NEGATIVE_INFINITY, after = Double.POSITIVE_INFINITY;
        for (Map.Entry<String, ImageEvidence> entry : inputIndex.entrySet()) {
            double pts = entry.getValue().pts;
            if (pts >= evidence.getContextStart() && pts <= requiredStart && pts > before) {
                before = pts; from = entry.getKey();
            }
            if (pts >= requiredEnd && pts <= evidence.getContextEnd() && pts < after) {
                after = pts; to = entry.getKey();
            }
        }
        double startSeconds = image(from).pts;
        double endSeconds = Math.min(evidence.getContextEnd(), image(to).pts + RESULT_TAIL_SECONDS);
        if (decision.kind == Kind.COMIC_MOMENT && decision.action.type == ActionType.DIALOGUE_PAYOFF
                && decision.action.speechEvidenceIds != null) {
            for (HighlightEvidence.SpeechEvidence speech : evidence.getSpeechEvidence()) {
                if (decision.action.speechEvidenceIds.contains(speech.getId())) {
                    startSeconds = Math.max(evidence.getContextStart(), Math.min(startSeconds, speech.getStart()));
                    endSeconds = Math.min(evidence.getContextEnd(), Math.max(endSeconds, speech.getEnd() + RESULT_TAIL_SECONDS));
                }
            }
        }
        return new OutputAnchors(from, to, startSeconds, endSeconds);
    }

    @AllArgsConstructor
    private static final class OutputAnchors {
        private final String start;
        private final String end;
        private final double startSeconds;
        private final double endSeconds;
    }

    /** 独立对白可跳剪；以本人战果为转折的对白连续保留铺垫、交手和反应。 */
    private List<OutputRange> outputRanges(OutputAnchors anchors) {
        if (!decision.isHighlight()) { return Collections.emptyList(); }
        List<OutputRange> result = new ArrayList<>();
        if (isDialogueDriven() && decision.action.speechEvidenceIds != null) {
            List<HighlightEvidence.SpeechEvidence> speech = new ArrayList<>(evidence.getSpeechEvidence());
            speech.sort(Comparator.comparingDouble(HighlightEvidence.SpeechEvidence::getStart));
            for (HighlightEvidence.SpeechEvidence line : speech) {
                if (!decision.action.speechEvidenceIds.contains(line.getId())) { continue; }
                double from = Math.max(evidence.getContextStart(), line.getStart() - RESULT_TAIL_SECONDS);
                double to = Math.min(evidence.getContextEnd(), line.getEnd() + RESULT_TAIL_SECONDS);
                if (to <= from) { continue; }
                if (!result.isEmpty() && (decision.action.comicBasis.gameFrameId != null
                        || result.get(result.size() - 1).end >= from)) {
                    OutputRange previous = result.remove(result.size() - 1);
                    result.add(new OutputRange(previous.start, Math.max(previous.end, to)));
                } else { result.add(new OutputRange(from, to)); }
            }
        }
        if (result.isEmpty() && !isDialogueDriven()) { result.add(new OutputRange(anchors.startSeconds, anchors.endSeconds)); }
        return Collections.unmodifiableList(result);
    }

    /** 对话截图仅在实际输出区间内用作背景，不能借被删除等待画面证明笑点。 */
    private List<String> dialogueImageIds() {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, ImageEvidence> entry : inputIndex.entrySet()) {
            if (insideOutput(entry.getValue().pts)) { result.add(entry.getKey()); }
        }
        result.sort(Comparator.comparingDouble(id -> inputIndex.get(id).pts));
        return result;
    }

    /** 图片及主导时刻必须属于实际保留内容，包围区间不代表中间内容仍在成片中。 */
    private boolean insideOutput(double pts) {
        for (OutputRange range : outputRanges) {
            if (pts >= range.start && pts <= range.end) { return true; }
        }
        return false;
    }

    @AllArgsConstructor
    static final class OutputRange {
        final double start;
        final double end;
    }

    /** 用于全候选筛选的确定性约束；模型分数不能复活被否决的片段。 */
    public boolean fits(HighlightReviewPolicy policy) {
        return accepted && decision.score >= policy.getMinScore()
                && getOutputDuration() >= policy.getMinClipSeconds() && getOutputDuration() <= policy.getMaxClipSeconds();
    }

    /** 同源区间重复只保留比较后靠前的一段，不把重复画面当成多个精彩。 */
    public boolean overlaps(HighlightClipReview other) {
        HighlightEvidence.TimelineOrigin origin = evidence.getTimelineOrigin(), otherOrigin = other.evidence.getTimelineOrigin();
        if (origin != null && otherOrigin != null && !origin.getRecordingId().equals(otherOrigin.getRecordingId())) { return false; }
        if ((origin == null || otherOrigin == null) && !source.equals(other.source)) { return false; }
        double offset = origin != null && otherOrigin != null ? origin.getOffset() - otherOrigin.getOffset() : 0;
        for (OutputRange range : outputRanges) {
            for (OutputRange otherRange : other.outputRanges) {
                if (offset + range.start < otherRange.end && offset + range.end > otherRange.start) { return true; }
            }
        }
        return false;
    }

    private void validateDecision() throws IOException {
        if (decision == null || decision.score == null || !Double.isFinite(decision.score)
                || decision.score < 0 || decision.score > 10 || decision.kind == null || decision.reason == null
                || !Arrays.asList("self", "teammate", "spectated", "unknown").contains(decision.actor)
                || !Arrays.asList("highlight", "not_highlight", "insufficient_evidence").contains(decision.outcome)) {
            throw new IOException("Invalid review schema");
        }
        if (!decision.isHighlight()) { return; }
        validateAction();
        if (!isDialogueDriven() && (decision.evidenceIds == null || !decision.evidenceIds.contains(decision.coreEvidenceId) || decision.lifeStates == null)) {
            throw new IOException("Invalid review evidence references");
        }
        if (decision.evidenceIds != null) {
            for (String id : decision.evidenceIds) { image(id); }
        }
        if (isDialogueDriven()) {
            for (String id : Arrays.asList(decision.startEvidenceId, decision.coreEvidenceId, decision.endEvidenceId)) {
                if (id != null) { image(id); }
            }
        } else {
            double from = image(decision.startEvidenceId).pts, core = image(decision.coreEvidenceId).pts;
            double to = image(decision.endEvidenceId).pts;
            if (from > core || core > to || from >= to || from < evidence.getContextStart() - PTS_COMPARISON_EPSILON
                    || to > evidence.getContextEnd() + PTS_COMPARISON_EPSILON) { throw new IOException("Invalid review temporal anchors"); }
        }
        Set<String> checked = new HashSet<>();
        for (LifeCheck check : decision.lifeStates == null ? Collections.<LifeCheck>emptyList() : decision.lifeStates) {
            if (check == null) { throw new IOException("Invalid null life check"); }
            image(check.evidenceId);
            if (!Arrays.asList("alive", "dead", "unknown").contains(check.state) || !checked.add(check.evidenceId)) {
                throw new IOException("Invalid review life check");
            }
        }
        if (!isDialogueDriven() && (!checked.contains(decision.coreEvidenceId) || !checked.contains(decision.endEvidenceId))) {
            throw new IOException("Missing core or outcome life check");
        }
        if (decision.comboEvidenceId != null) { image(decision.comboEvidenceId); }
    }

    /** 操作描述必须回指同组的过程图片；类别与分数不能代替具体操作证据。 */
    private void validateAction() throws IOException {
        Action action = decision.action;
        if (action == null || action.type == null || action.description == null || action.description.trim().isEmpty()
                || action.description.length() > Action.MAX_DESCRIPTION_LENGTH || action.evidenceIds == null
                || !isDialogueDriven() && !action.evidenceIds.contains(decision.coreEvidenceId)) {
            throw new IOException("Missing concrete action or temporal evidence");
        }
        for (String id : action.evidenceIds) { image(id); }
    }

    /** 事实只从证据模型读取；缺少支持的稀缺性不能由强烈形容词补足。 */
    private String eligibilityIssue() throws IOException {
        if ((!isDialogueDriven() && !"self".equals(decision.actor))
                || decision.kind == Kind.ORDINARY || decision.kind == Kind.UNCERTAIN) {
            return "no_distinctive_self_action";
        }
        if (isDialogueDriven()) {
            if (!evidence.supportsSpeech(decision.action.speechEvidenceIds, start, end)) { return "missing_dialogue_evidence"; }
            if (dialogueImageIds().isEmpty()) { return "missing_dialogue_visual_context"; }
            return comicIssue();
        }
        if (new HashSet<>(decision.evidenceIds).size() < 2
                || new HashSet<>(decision.action.evidenceIds).size() < MIN_ACTION_EVIDENCE_IMAGES) {
            return "incomplete_action_sequence";
        }
        for (LifeCheck check : decision.lifeStates) {
            String observed = evidence.lifeStateAt(image(check.evidenceId).pts);
            if (!"unknown".equals(observed) && !"unknown".equals(check.state) && !observed.equals(check.state)) {
                return "life_state_conflict";
            }
        }
        boolean own = false;
        double first = Double.POSITIVE_INFINITY, last = 0;
        for (Event event : evidence.getEvents()) {
            if (!event.isEligibleSelf()) { continue; }
            first = Math.min(first, event.getFirstSeen()); last = Math.max(last, event.getFirstSeen());
            own |= event.getFirstSeen() >= start && event.getFirstSeen() <= end;
        }
        boolean comic = decision.kind == Kind.COMIC_MOMENT;
        boolean comicAction = decision.action.type == ActionType.VISUAL_REVERSAL || decision.action.type == ActionType.DIALOGUE_PAYOFF;
        if (comic != comicAction) { return "inconsistent_content_kind"; }
        if (decision.action.type == ActionType.DIALOGUE_PAYOFF
                && !evidence.supportsSpeech(decision.action.speechEvidenceIds, start, end)) { return "missing_dialogue_evidence"; }
        boolean visual = comic || decision.action.type == ActionType.SKILL_DODGE || decision.action.type == ActionType.POSITIONING;
        if (!own && !visual) { return "missing_self_result"; }
        if (!comic && (first < start || last > end)) { return "omitted_group_result"; }
        for (HighlightEvidence.BlockedInterval blocked : evidence.getBlockedIntervals()) {
            // 本人铺垫后的观战反应可以兑现笑点，不能据此接纳从排除视角开始的片段或战果。
            if (start < blocked.getEnd() && end > blocked.getStart()
                    && (!comic || image(outputStartEvidenceId).pts >= blocked.getStart())) { return "blocked_view"; }
        }
        if (comic) {
            String issue = comicIssue();
            if (issue != null) { return issue; }
        }
        for (Event event : evidence.getEvents()) {
            if (!comic && "self".equals(event.getActor()) && event.getDeltaDeaths() != null && event.getDeltaDeaths() > 0
                    && event.getFirstSeen() >= start && event.getFirstSeen() > end) { return "omitted_death_outcome"; }
        }
        if (decision.kind == Kind.OBJECTIVE_PLAY && evidence.getEvents().stream().noneMatch(event ->
                "round_result".equals(event.getKind()) && event.isOutcome() && event.getFirstSeen() >= start
                        && event.getFirstSeen() <= end)) { return "missing_objective_result"; }
        if (decision.kind == Kind.MULTI_KILL && evidence.getObservedSelfKills() < MIN_MULTI_KILLS) { return "unverified_multi_kill"; }
        if (decision.action.type == ActionType.CHAIN_KILLS && evidence.getObservedSelfKills() < MIN_MULTI_KILLS) { return "unverified_multi_kill"; }
        if (decision.action.type == ActionType.TURN_AND_KILL && evidence.getObservedSelfKills() < 1) { return "missing_self_result"; }
        double before = Double.POSITIVE_INFINITY, after = 0;
        for (String id : decision.action.evidenceIds) {
            double at = image(id).pts;
            if (at < start || at > end) { return "action_evidence_outside_output"; }
            before = Math.min(before, at); after = Math.max(after, at);
        }
        double core = image(decision.coreEvidenceId).pts;
        if (before >= core || after <= core) { return "incomplete_action_sequence"; }
        if (decision.kind == Kind.MECHANICAL_OUTPLAY && evidence.getObservedSelfDeaths() > 0
                && evidence.getObservedSelfKills() <= evidence.getObservedSelfDeaths()) { return "unfavorable_exchange"; }
        if (decision.kind == Kind.LOW_HEALTH_OUTPLAY) {
            Double health = evidence.minimumHealth(Math.max(start, first - HEALTH_LOOKBACK_SECONDS), last);
            if (health == null || health > HighlightEvidence.LOW_HEALTH_RATIO || !evidence.survived(start, end, RESULT_TAIL_SECONDS)) {
                return "unverified_low_health_survival";
            }
        }
        return null;
    }

    /** 笑点必须回指原始铺垫和兑现；事后复盘不能倒置成事前承诺。定性趣味仍由审片负责。 */
    private String comicIssue() throws IOException {
        ComicBasis basis = decision.action.comicBasis;
        if (basis == null || basis.relation == null) { return "missing_comic_basis"; }
        Map<String, HighlightEvidence.SpeechEvidence> speech = new HashMap<>();
        for (HighlightEvidence.SpeechEvidence line : evidence.getSpeechEvidence()) { speech.put(line.getId(), line); }
        boolean setupSpeech = basis.relation == ComicRelation.SPEECH_THEN_EVENT || basis.relation == ComicRelation.DIALOGUE_EXCHANGE;
        boolean payoffSpeech = basis.relation == ComicRelation.EVENT_THEN_REACTION || basis.relation == ComicRelation.DIALOGUE_EXCHANGE;
        List<String> speechIds = decision.action.speechEvidenceIds == null ? Collections.emptyList() : decision.action.speechEvidenceIds;
        if (setupSpeech && (!speech.containsKey(basis.setupId) || !speechIds.contains(basis.setupId))
                || payoffSpeech && (!speech.containsKey(basis.payoffId) || !speechIds.contains(basis.payoffId))
                || !setupSpeech && (!inputIndex.containsKey(basis.setupId) || !decision.action.evidenceIds.contains(basis.setupId))
                || !payoffSpeech && (!inputIndex.containsKey(basis.payoffId) || !decision.action.evidenceIds.contains(basis.payoffId))) {
            return "missing_comic_reference";
        }
        if ((setupSpeech || payoffSpeech) != (decision.action.type == ActionType.DIALOGUE_PAYOFF)) {
            return "inconsistent_comic_relation";
        }
        if (basis.gameFrameId != null && (!isDialogueDriven() || !outputEvidence().supportsReversal(speech.get(basis.setupId),
                speech.get(basis.payoffId), image(basis.gameFrameId).pts))) { return "unverified_dialogue_result"; }
        double setupStart = setupSpeech ? speech.get(basis.setupId).getStart() : inputIndex.get(basis.setupId).pts;
        double setupEnd = setupSpeech ? speech.get(basis.setupId).getEnd() : setupStart;
        double payoffStart = payoffSpeech ? speech.get(basis.payoffId).getStart() : inputIndex.get(basis.payoffId).pts;
        double payoffEnd = payoffSpeech ? speech.get(basis.payoffId).getEnd() : payoffStart;
        boolean ordered = basis.relation == ComicRelation.DIALOGUE_EXCHANGE ? setupStart < payoffStart : setupEnd <= payoffStart && setupStart < payoffStart;
        if (setupStart < start || payoffEnd > end || !ordered) {
            return "reversed_or_omitted_comic_cause";
        }
        return null;
    }

    private ImageEvidence image(String id) throws IOException {
        ImageEvidence image = inputIndex.get(id);
        if (image == null || !Double.isFinite(image.pts) || image.pts < 0 || image.pts >= evidence.getDuration()) {
            throw new IOException("Model cited an unknown evidence image");
        }
        return image;
    }

    /** 外部模型响应 DTO；合法性由审片结果构造过程统一判定。 */
    @Data
    public static class Decision {
        private String outcome;
        private Double score;
        private int[] grades;
        private int change;
        private int coherence;

        /** 一个结论同时决定选用与落选原因，避免模型重复判定。 */
        @JSONField(serialize = false, deserialize = false)
        public boolean isHighlight() { return "highlight".equals(outcome); }

        /** 已通过证据编号与主体校验后才计分，模型不能自行提高事实允许的上限。 */
        private void grade(HighlightEvidence output) throws IOException {
            boolean comic = kind == Kind.COMIC_MOMENT;
            boolean response = comic && action.comicBasis != null && (action.comicBasis.relation == ComicRelation.DIALOGUE_EXCHANGE
                    || action.comicBasis.relation == ComicRelation.EVENT_THEN_REACTION);
            boolean turnaround = !comic && output.hasTurnaround();
            boolean pressure = turnaround || output.getEvents().stream().anyMatch(Event::isPressure) || kind == Kind.LOW_HEALTH_OUTPLAY;
            boolean result = output.getEvents().stream().anyMatch(Event::isOutcome)
                    || output.getObservedSelfDeaths() > 0 || output.getObservedSelfKills() > 0 || comic;
            boolean echo = action.speechEvidenceIds != null && output.echoedSpeech().stream()
                    .anyMatch(line -> action.speechEvidenceIds.contains(line.getId()));
            boolean sequence = turnaround || output.getObservedSelfKills() >= 2 || kind == Kind.OBJECTIVE_PLAY;
            int[] caps = {pressure || comic || sequence ? 2 : 1, comic || sequence && pressure ? 3 : sequence ? 2 : 1,
                    result ? 2 : 1, 2, echo || response ? 1 : 0};
            if (grades == null) { score = Math.min(score, Arrays.stream(caps).sum()); return; }
            if (grades.length != caps.length) { throw new IOException("Invalid grade count"); }
            int total = 0;
            for (int i = 0; i < caps.length; i++) {
                if (grades[i] < 0 || grades[i] > (i == 1 ? 3 : i == 4 ? 1 : 2)) { throw new IOException("Invalid review grade"); }
                grades[i] = Math.min(grades[i], caps[i]);
                if (i < 4 && grades[i] == 0) { score = 0d; return; }
                total += grades[i];
            }
            change = grades[1];
            coherence = grades[3];
            score = (double) total;
        }
        private String actor;
        private Kind kind;
        private String startEvidenceId;
        private String coreEvidenceId;
        private String endEvidenceId;
        private List<String> evidenceIds;
        private List<LifeCheck> lifeStates;
        private String reason;
        private Action action;
        private String comboEvidenceId;
    }

    /** 模型对具体操作的推断，保留图片依据；不能作为英雄或技能名称的确定性事实。 */
    @Data
    public static class Action {
        public static final int MAX_DESCRIPTION_LENGTH = 120;
        private ActionType type;
        private String description;
        private List<String> evidenceIds;
        private List<String> speechEvidenceIds;
        private ComicBasis comicBasis;
    }

    /** 外部推断只存关系与编号；原文和时间始终从输入证据解析。 */
    @Data
    public static class ComicBasis {
        private ComicRelation relation;
        private String setupId;
        private String payoffId;
        private String gameFrameId;
    }

    @Data
    public static class LifeCheck {
        private String evidenceId;
        private String state;
    }

    @Getter
    @AllArgsConstructor
    public static class ImageEvidence {
        private final double pts;
        private final String image;
        private final String sha256;
    }
}
