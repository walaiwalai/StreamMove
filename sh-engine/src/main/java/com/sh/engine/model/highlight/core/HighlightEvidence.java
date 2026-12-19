package com.sh.engine.model.highlight.core;

import com.alibaba.fastjson.annotation.JSONField;
import com.sh.engine.model.highlight.VideoInterval;

import com.sh.engine.model.asr.AsrSegment;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.commons.codec.digest.DigestUtils;

/** 局部视频中由代码识别的证据，不包含任务完成状态或模型结论。 */
@Getter
public final class HighlightEvidence {
    static final double LOW_HEALTH_RATIO = .25;
    private static final double EXACT_PTS_EPSILON = .000001;
    private static final double MAX_LIFE_OBSERVATION_GAP_SECONDS = 1.1;
    private static final double COMBO_RESULT_TOLERANCE_SECONDS = 3;
    public enum ChatTimeBasis { NONE, SEI, RECORDER_RELATIVE }
    public enum LifeState { ALIVE, DEAD, UNKNOWN }
    private final List<Event> events;
    private final List<BlockedInterval> blockedIntervals;
    private final List<LifeObservation> lifeObservations;
    private double duration;
    private double contextStart;
    private double contextEnd;
    private String file;
    private List<AsrSegment> asr;
    private List<ChatLine> chat;
    private TimelineOrigin timelineOrigin;

    public HighlightEvidence(List<Event> events, List<BlockedInterval> blockedIntervals) {
        this(events, blockedIntervals, Collections.emptyList());
    }

    /** 游戏自身 HUD 的观察事实，不是任务处理状态；其他游戏可明确没有此类观察。 */
    public HighlightEvidence(List<Event> events, List<BlockedInterval> blockedIntervals, List<LifeObservation> lifeObservations) {
        this.events = Collections.unmodifiableList(new ArrayList<>(events));
        this.blockedIntervals = Collections.unmodifiableList(new ArrayList<>(blockedIntervals));
        this.lifeObservations = Collections.unmodifiableList(new ArrayList<>(lifeObservations));
    }

    /** 附加本次候选的媒体与语音证据，不改变已识别的游戏事件。 */
    public void attachMedia(double duration, String file, List<AsrSegment> asr, List<ChatLine> chat) {
        this.duration = duration;
        this.contextStart = 0;
        this.contextEnd = duration;
        this.file = file;
        this.asr = Collections.unmodifiableList(new ArrayList<>(asr));
        this.chat = Collections.unmodifiableList(new ArrayList<>(chat));
    }

    /** 可选的整场时间映射随审片结果传递，跨候选去重不依赖 Mac 上的文件名。 */
    public HighlightEvidence withTimeline(TimelineOrigin origin) {
        if (origin == null) { return this; }
        HighlightEvidence bound = new HighlightEvidence(events, blockedIntervals, lifeObservations);
        bound.attachMedia(duration, file, asr, chat);
        bound.contextStart = contextStart;
        bound.contextEnd = contextEnd;
        bound.timelineOrigin = origin;
        return bound;
    }

    /** 编号绑定原始时间与文字，跨窗口保持稳定；不推断说话人、语气或笑声。 */
    public List<SpeechEvidence> getSpeechEvidence() {
        if (asr == null) { return Collections.emptyList(); }
        List<SpeechEvidence> result = new ArrayList<>();
        for (int index = 0; index < asr.size(); index++) {
            AsrSegment line = asr.get(index);
            String digest = DigestUtils.sha256Hex(line.getText() == null ? "" : line.getText());
            result.add(new SpeechEvidence("speech-" + line.getStartTime() + "-" + line.getEndTime() + "-" + digest.substring(0, 12),
                    line.getStartTime(), line.getEndTime(), line.getText()));
        }
        return Collections.unmodifiableList(result);
    }

    /** 对当前范围内的弹幕去重计数并限量，原始行保留给恢复与审计，不重复灌入模型。 */
    public List<ChatReaction> chatReactions(int limit) {
        if (limit <= 0) { throw new IllegalArgumentException("Chat reaction limit must be positive"); }
        if (chat == null) { return Collections.emptyList(); }
        Map<String, ChatReaction> counts = new LinkedHashMap<>();
        for (ChatLine line : chat) {
            if (line.second < contextStart || line.second > contextEnd || line.text == null || line.text.trim().isEmpty()) { continue; }
            String text = line.text.trim();
            ChatReaction previous = counts.get(text);
            int count = previous == null ? 1 : previous.count + 1;
            double first = previous == null ? line.second : Math.min(previous.firstSecond, line.second);
            double last = previous == null ? line.second : Math.max(previous.lastSecond, line.second);
            counts.put(text, new ChatReaction(text, count, first, last));
        }
        return Collections.unmodifiableList(counts.values().stream().sorted(Comparator.comparingInt(ChatReaction::getCount).reversed()
                .thenComparingDouble(ChatReaction::getFirstSecond)).limit(limit).collect(Collectors.toList()));
    }

    /** 两条不同弹幕在原句之后复述同一连续短句，刷屏和纯笑声不能作为语义呼应。 */
    public List<SpeechEvidence> echoedSpeech() {
        List<SpeechEvidence> matches = new ArrayList<>();
        if (chat == null || chat.size() < 2) { return matches; }
        for (SpeechEvidence line : getSpeechEvidence()) {
            String speech = line.text.replaceAll("[^\\p{IsHan}]", "");
            for (int i = 4; i <= speech.length(); i++) {
                String phrase = speech.substring(i - 4, i);
                if (phrase.matches("(.)\\1{3}|(..)\\2")) { continue; }
                long repeats = chat.stream().filter(row -> row.second >= line.start && row.second <= line.start + 60)
                        .map(row -> row.text.replaceAll("[^\\p{IsHan}]", ""))
                        .filter(text -> text.contains(phrase)).distinct().limit(2).count();
                if (repeats == 2) { matches.add(line); break; }
            }
        }
        return matches;
    }

    /** 评论频次及出现范围只证明观众反应，不证明评论所说的游戏事实。 */
    @Getter
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class ChatReaction {
        private final String text;
        private final int count;
        private final double firstSecond;
        private final double lastSecond;
    }

    /** 只有已提供且完整位于输出区间的转写才能支持对白笑点，不能引用被剪掉的铺垫。 */
    public boolean supportsSpeech(List<String> ids, double from, double to) {
        if (ids == null || ids.isEmpty() || new HashSet<>(ids).size() != ids.size()) { return false; }
        List<SpeechEvidence> available = getSpeechEvidence();
        for (String id : ids) {
            boolean present = available.stream().anyMatch(line -> line.id.equals(id) && line.start >= from
                    && line.end <= to && line.text != null && !line.text.trim().isEmpty());
            if (!present) { return false; }
        }
        return true;
    }

    /** 只有本人确切击杀或阵亡的同帧图片能串起对白，助攻、播报和单纯掉血不独立证明结果。 */
    public boolean dialogueResultAt(double pts) {
        return dialogueResultAt(pts, 0);
    }

    /** 战果在上次缺席和首次出现之间发生，HUD 缺失跨过铺垫时无法证明先后。 */
    private boolean dialogueResultAt(double pts, double since) {
        for (Event event : events) {
            if (event.firstSeen != pts || event.lastAbsent < since || !"self".equals(event.actor)) { continue; }
            if (event.deltaDeaths != null && event.deltaDeaths > 0
                    || event.isEligibleSelf() && event.deltaKills != null && event.deltaKills > 0) { return true; }
        }
        return false;
    }

    /** 兑现必须在同一段游戏里发生，不能让模型把事后发言倒置为事前承诺。 */
    boolean supportsReversal(SpeechEvidence setup, SpeechEvidence reaction, double pts) {
        if (setup.end > pts || pts >= reaction.start || !dialogueResultAt(pts, setup.end)) { return false; }
        for (Event event : events) {
            if ("boundary".equals(event.kind) && event.firstSeen > contextStart && event.firstSeen < contextEnd) { return false; }
        }
        return blockedIntervals.stream().noneMatch(block -> block.start < contextEnd && block.end > contextStart);
    }

    /** 模型只引用转写编号；文字是有误识别可能的音频转写，不是主播身份的证明。 */
    @Getter @AllArgsConstructor
    public static final class SpeechEvidence {
        private final String id;
        private final int start;
        private final int end;
        private final String text;
    }

    /** 本组本人 HUD 已观测到的击杀增量；不代表模型猜测出的战果。 */
    public int getObservedSelfKills() {
        int count = 0;
        for (Event event : events) {
            if (event.isEligibleSelf() && event.getDeltaKills() != null) { count += event.getDeltaKills(); }
        }
        return count;
    }

    /** 未观测到增量不等于证明全程存活；队友阵亡不能计入本人数据。 */
    public int getObservedSelfDeaths() {
        int count = 0;
        for (Event event : events) {
            if ("self".equals(event.getActor()) && event.getDeltaDeaths() != null) { count += event.getDeltaDeaths(); }
        }
        return count;
    }

    /** 连杀提示位于输出内并有本人结果支持；明确本人结算可延迟出现，匿名提示仍须核对邻近击杀。 */
    public int confirmedCombo(double from, double to) {
        int confirmed = 0;
        for (Event notice : events) {
            if (notice.getComboSize() == null || notice.getLastSeen() < from || notice.getFirstSeen() > to) { continue; }
            int kills = 0;
            double previous = -100;
            for (Event event : events) {
                if (!event.isEligibleSelf() || event.getSegment() != notice.getSegment()
                        || event.getDeltaKills() == null || event.getDeltaKills() <= 0
                        || event.getFirstSeen() > notice.getLastSeen() + COMBO_RESULT_TOLERANCE_SECONDS) { continue; }
                if (!"round_result".equals(notice.getTimingMeaning()) && event.getFirstSeen() - previous > 12) { kills = 0; }
                kills += event.getDeltaKills();
                previous = event.getFirstSeen();
                boolean matched = notice.isEligibleSelf() || !"round_result".equals(notice.getTimingMeaning())
                        && previous >= notice.getFirstSeen() - COMBO_RESULT_TOLERANCE_SECONDS;
                if (matched && kills >= notice.getComboSize()) { confirmed = Math.max(confirmed, notice.getComboSize()); }
            }
        }
        return confirmed;
    }

    /** 按已有游戏间隔合并可用本人事件；负面结局保留在证据中，但不产生正向动作组。 */
    public List<List<Event>> actionGroups(int gapSeconds) {
        if (gapSeconds < 0) { throw new IllegalArgumentException("Invalid action group gap"); }
        List<Event> own = events.stream().filter(Event::isEligibleSelf)
                .sorted(Comparator.comparingDouble(Event::getFirstSeen)).collect(Collectors.toList());
        List<List<Event>> groups = new ArrayList<>();
        for (Event event : own) {
            List<Event> group = groups.isEmpty() ? null : groups.get(groups.size() - 1);
            Event previous = group == null ? null : group.get(group.size() - 1);
            if (previous == null || event.getSegment() != previous.getSegment() || !previous.continuesWith(event, gapSeconds)) {
                group = new ArrayList<>();
                groups.add(group);
            }
            group.add(event);
        }
        List<List<Event>> readonly = new ArrayList<>();
        for (List<Event> group : groups) { readonly.add(Collections.unmodifiableList(group)); }
        return Collections.unmodifiableList(readonly);
    }

    /** 游戏事件限定战斗范围，文字线索只能影响取帧。无本人战果时仍看整段概览。 */
    public List<HighlightEvidence> reviewWindows() {
        if (blockedIntervals.stream().anyMatch(block -> block.getStart() <= 0 && block.getEnd() >= duration)) {
            return Collections.emptyList();
        }
        List<List<Event>> groups = actionGroups(8);
        if (groups.isEmpty()) { return Collections.singletonList(this); }
        return groups.stream().map(group -> forAction(group, 12, 12)).collect(Collectors.toList());
    }

    /** 限定同一动作及上下文；所有 PTS 保留原视频坐标，不能混入另一段的语音或结局。 */
    public HighlightEvidence forAction(List<Event> group, int beforeSeconds, int afterSeconds) {
        if (group == null || group.isEmpty() || beforeSeconds < 0 || afterSeconds < 0) {
            throw new IllegalArgumentException("Invalid action context");
        }
        double from = Math.max(0, group.get(0).getFirstSeen() - beforeSeconds);
        for (Event event : group) {
            if (event.combat != null) { from = Math.min(from, event.combat.lead()); }
        }
        double to = Math.min(duration, group.get(group.size() - 1).getLastSeen() + afterSeconds);
        int segment = group.get(0).getSegment();
        for (Event event : events) {
            if (!"boundary".equals(event.getKind())) { continue; }
            if (event.getSegment() == segment) { from = Math.max(from, event.getFirstSeen()); }
            if (event.getSegment() > segment) {
                double boundary = event.getFirstSeen();
                // 结算与换局同帧时，半开截取区间必须能显示结果，且不能带入下一局事件。
                boolean result = events.stream().anyMatch(row -> row.getSegment() == segment && row.getFirstSeen() == boundary
                        && ("round_result".equals(row.getKind()) || "session_result".equals(row.getKind())));
                boolean hold = result && events.stream().noneMatch(row -> row.getFirstSeen() > boundary && row.getFirstSeen() <= boundary + 1);
                to = Math.min(to, hold ? boundary + 1 : boundary);
                break;
            }
        }
        return forRange(from, to, segment);
    }

    /** 同一素材的明确上下文窗口，用于无 OCR 事件的视觉审查及持久结果恢复。 */
    public HighlightEvidence forRange(double from, double to) {
        return forRange(from, to, null);
    }

    /** 结算和新局可能共用时间戳，动作窗口还要匹配事件分段。 */
    private HighlightEvidence forRange(double from, double to, Integer segment) {
        if (!Double.isFinite(from) || !Double.isFinite(to) || to <= from || asr == null || chat == null) {
            throw new IllegalArgumentException("Action context requires attached valid media");
        }
        if (from < 0 || to > duration) { throw new IllegalArgumentException("Action context exceeds media"); }
        List<Event> localEvents = events.stream().filter(event -> event.getFirstSeen() >= from
                && event.getFirstSeen() <= to && (segment == null || event.getSegment() == segment)).collect(Collectors.toList());
        List<BlockedInterval> localBlocked = new ArrayList<>();
        for (BlockedInterval blocked : blockedIntervals) {
            if (blocked.getStart() < to && blocked.getEnd() > from) {
                localBlocked.add(new BlockedInterval(Math.max(from, blocked.getStart()), Math.min(to, blocked.getEnd())));
            }
        }
        HighlightEvidence scoped = new HighlightEvidence(localEvents, localBlocked,
                lifeObservations.stream().filter(row -> row.getPts() >= from && row.getPts() <= to).collect(Collectors.toList()));
        scoped.attachMedia(duration, file, asr.stream().filter(line -> line.getEndTime() >= from
                && line.getStartTime() <= to).collect(Collectors.toList()),
                chat.stream().filter(line -> line.getSecond() >= from && line.getSecond() <= to).collect(Collectors.toList()));
        scoped.contextStart = from;
        scoped.contextEnd = to;
        scoped.timelineOrigin = timelineOrigin;
        return scoped;
    }

    /** 多段跳剪后只交付实际保留的事实；包围区间中的等待、对白和战果不能重新进入标题。 */
    public HighlightEvidence forIntervals(List<? extends VideoInterval> intervals) {
        if (intervals == null || intervals.isEmpty()) { throw new IllegalArgumentException("Missing output intervals"); }
        double from = duration, to = 0;
        List<BlockedInterval> blocked = new ArrayList<>();
        for (VideoInterval interval : intervals) {
            if (interval == null) { throw new IllegalArgumentException("Missing output interval"); }
            double start = interval.getSecondFromVideoStart(), end = interval.getSecondToVideoEnd();
            if (!Double.isFinite(start) || !Double.isFinite(end) || start < contextStart || end > contextEnd || start >= end) { throw new IllegalArgumentException("Invalid output interval"); }
            from = Math.min(from, start); to = Math.max(to, end);
            for (BlockedInterval original : blockedIntervals) {
                if (original.start < end && original.end > start) {
                    blocked.add(new BlockedInterval(Math.max(original.start, start), Math.min(original.end, end)));
                }
            }
        }
        HighlightEvidence output = new HighlightEvidence(events.stream().filter(row ->
                contained(row.firstSeen, row.firstSeen, intervals)).collect(Collectors.toList()), blocked,
                lifeObservations.stream().filter(row -> contained(row.pts, row.pts, intervals)).collect(Collectors.toList()));
        output.attachMedia(duration, file, asr.stream().filter(row -> contained(row.getStartTime(), row.getEndTime(), intervals)).collect(Collectors.toList()),
                chat.stream().filter(row -> contained(row.second, row.second, intervals)).collect(Collectors.toList()));
        output.contextStart = from; output.contextEnd = to; output.timelineOrigin = timelineOrigin;
        return output;
    }

    /** 原句须完整处于某个保留区间，跨越已删除间隙的语句不能当作成片证据。 */
    private static boolean contained(double from, double to, List<? extends VideoInterval> intervals) {
        for (VideoInterval interval : intervals) {
            if (from >= interval.getSecondFromVideoStart() && from < interval.getSecondToVideoEnd()
                    && to <= interval.getSecondToVideoEnd()) { return true; }
        }
        return false;
    }

    /** 结算后的展示余量不能借用下一回合的血量；片内任何死亡证据仍然优先。 */
    boolean survived(double from, double to, double tail) {
        double outcome = to;
        for (Event event : events) {
            if ("round_result".equals(event.kind) && event.outcome && event.firstSeen >= to - tail && event.firstSeen <= to) {
                outcome = event.firstSeen;
            }
        }
        return getObservedSelfDeaths() == 0 && "alive".equals(lifeStateAt(outcome))
                && lifeObservations.stream().noneMatch(row -> row.pts >= from && row.pts <= to && row.isDead());
    }

    /** 只统计存活帧的已读血量，死后残留的少量血量不构成残血反打证据。 */
    public Double minimumHealth(double from, double to) {
        Double minimum = null;
        for (LifeObservation row : lifeObservations) {
            if (row.getPts() >= from && row.getPts() <= to && row.getState() == LifeState.ALIVE && row.getHealth() != null) {
                double ratio = row.getHealth() / (double) row.getMaximumHealth();
                minimum = minimum == null ? ratio : Math.min(minimum, ratio);
            }
        }
        return minimum;
    }

    /** 细看产生的新 HUD 事实替换本组观察，保留原动作、语音及上下文边界。 */
    public HighlightEvidence withLifeObservations(List<LifeObservation> observations) {
        HighlightEvidence refined = new HighlightEvidence(events, blockedIntervals, observations);
        refined.attachMedia(duration, file, asr, chat);
        refined.contextStart = contextStart;
        refined.contextEnd = contextEnd;
        refined.timelineOrigin = timelineOrigin;
        return refined;
    }

    /** 精确帧直接读取；相邻帧生死变化时不把最近帧推定为中间画面的事实。 */
    public String lifeStateAt(double pts) {
        LifeObservation before = null, after = null;
        for (LifeObservation row : lifeObservations) {
            if (Math.abs(row.getPts() - pts) <= EXACT_PTS_EPSILON) { return row.getState().name().toLowerCase(Locale.ROOT); }
            if (row.getPts() < pts && (before == null || row.getPts() > before.getPts())) { before = row; }
            if (row.getPts() > pts && (after == null || row.getPts() < after.getPts())) { after = row; }
        }
        if (before == null || after == null || after.getPts() - before.getPts() > MAX_LIFE_OBSERVATION_GAP_SECONDS
                || before.getState() != after.getState()) { return "unknown"; }
        return before.getState().name().toLowerCase(Locale.ROOT);
    }

    /** 自身 HUD 的可定位观测，死亡计时优先于残留的正血量数字。 */
    @Getter
    public static final class LifeObservation {
        private final double pts;
        private final Integer health;
        private final Integer maximumHealth;
        private final Integer respawnSeconds;
        private final LifeState state;

        /** 倒计时文字可见但数字不可读时，仍可记录死亡；不伪造倒计时数值。 */
        public LifeObservation(double pts, Integer health, Integer maximumHealth, Integer respawnSeconds, LifeState state) {
            if (!Double.isFinite(pts) || pts < 0 || (health != null && (maximumHealth == null
                    || maximumHealth <= 0 || health < 0 || health > maximumHealth))
                    || (respawnSeconds != null && respawnSeconds < 0) || state == null
                    || (respawnSeconds != null && state != LifeState.DEAD)) {
                throw new IllegalArgumentException("Invalid life observation");
            }
            this.pts = pts;
            this.health = health;
            this.maximumHealth = maximumHealth;
            this.respawnSeconds = respawnSeconds;
            this.state = state;
        }

        /** 本人操作只佐证当时及紧邻的连续 HUD。缺失、切换视角或结算由各游戏中止佐证。 */
        public static LifeObservation duringAction(double time, int health, int maximum, double activeAt) {
            LifeState state = time - activeAt <= MAX_LIFE_OBSERVATION_GAP_SECONDS && time >= activeAt
                    ? LifeState.ALIVE : LifeState.UNKNOWN;
            return new LifeObservation(time, health, maximum, null, health == 0 ? LifeState.DEAD : state);
        }

        /** 只有本人已确认存活的低血量可用于描述残血。 */
        @JSONField(serialize = false, deserialize = false)
        public boolean isLowHealth() {
            return state == LifeState.ALIVE && health != null && health > 0 && health <= maximumHealth * LOW_HEALTH_RATIO;
        }

        public boolean isDead() { return state == LifeState.DEAD; }
    }

    /** 同一媒体时间的游戏识别结果。纯预览图不携带检测信息。 */
    @Getter
    public static final class Frame {
        private final double pts;
        private final String image;
        private final GameFrameDetection detection;

        public Frame(double pts, String image, GameFrameDetection detection) {
            if (!Double.isFinite(pts) || pts < 0 || image == null || image.isEmpty()) {
                throw new IllegalArgumentException("Invalid evidence frame");
            }
            this.pts = pts;
            this.image = image;
            this.detection = detection;
        }
    }

    /** 优先让审片看到压力最大一次交手的铺垫、低点和结果，沿用原有总图数限制。 */
    public List<Double> combatMoments() {
        List<Double> times = new ArrayList<>();
        events.stream().filter(event -> event.combat != null)
                .max(Comparator.comparingInt(event -> event.combat.pressurePoints + event.combat.adjustment))
                .ifPresent(event -> {
                    times.add(Math.max(contextStart, event.combat.lead()));
                    times.add(event.combat.peakAt);
                    times.add(event.combat.lowAt);
                    times.add(event.firstSeen);
                    times.add(Math.min(contextEnd, event.resultAt()));
                });
        return times;
    }

    /** 只在成片内有可见结局时允许高难度操作的评分上限。 */
    boolean hasTurnaround() {
        return getObservedSelfDeaths() == 0 && lifeObservations.stream().noneMatch(LifeObservation::isDead)
                && events.stream().anyMatch(event -> event.combat != null && event.combat.peakAt >= contextStart
                && event.combat.survivalAt != null && event.combat.survivalAt < contextEnd && "alive".equals(lifeStateAt(event.combat.survivalAt))
                && (event.combat.escape || event.combat.outnumbered || event.combat.extreme || event.combat.reversal));
    }

    /** 同一段交手的观察值。血量和人数取同一压力峰帧，最低血量另记时间。 */
    @Data
    public static final class Combat {
        private static final double MARGIN = 3;
        private double start, lowAt, minHealth, peakAt, selfHealth, pressureLowerBound;
        private Double enemyHealth, survivalAt;
        private int enemies, allies, pressurePoints, adjustment;
        private boolean extreme, reversal, outnumbered, escape;

        double lead() { return Math.max(0, start - MARGIN); }
    }

    /** 游戏规则产生的结构化观察；后续仅补充同一事件的连续出现和精定位信息。 */
    @Data
    public static class Event {
        /** 所有取图、动作分组和成片复核共用本人正证据规则，不作为序列化字段。 */
        @JSONField(serialize = false, deserialize = false)
        public boolean isEligibleSelf() {
            return "self".equals(actor) && !Boolean.FALSE.equals(eligible);
        }

        private String kind;
        private String actor;
        private String target;
        private double firstSeen;
        private double lastAbsent;
        private double lastSeen;
        private String text;
        private Integer deltaKills;
        private Integer deltaAssists;
        private Integer deltaDeaths;
        private Integer comboSize;
        private Integer enemyAliveBefore;
        private String eliminationReason;
        private String audienceReaction;
        private String selfId;
        private Boolean eligible;
        private String timingMeaning;
        private int segment;
        private boolean pressure;
        private boolean outcome;
        private boolean weak;
        private int targets;
        private Combat combat;

        /** 结果锚点包括可证实的生还，普通交手留三秒观察后续。 */
        public double resultAt() {
            if (combat == null) { return firstSeen; }
            return combat.survivalAt == null ? firstSeen + Combat.MARGIN : combat.survivalAt;
        }
        @JSONField(serialize = false, deserialize = false)
        private Long rowHash;

        /** 同回合带目标压力的交手与本人拆包之间允许一个额外的转场间隔。 */
        private boolean continuesWith(Event next, int gapSeconds) {
            boolean objective = pressure && deltaKills != null && deltaKills > 0 && "defusing".equals(next.kind);
            return next.firstSeen - lastSeen <= (objective ? 2L * gapSeconds : gapSeconds);
        }

        /** 死亡、全局横幅和持续显示的 UI 不单独触发新窗口。 */
        @JSONField(serialize = false, deserialize = false)
        public boolean isChange() {
            return targets > 0 || weak || pressure || outcome
                    || isEligibleSelf() && deltaAssists != null && deltaAssists > 0;
        }
    }

    /** 取材账本中的候选来源映射，下载与审片共用同一文件协议类型。 */
    @Data
    public static class InputMapping {
        private String file;
        private long bytes;
        private long modified;
        private String sha256;
        private double duration;
        private List<Double> eventSeconds = new ArrayList<>();
        private List<Double> reactionSeconds = new ArrayList<>();
        private List<ChatLine> chat = Collections.emptyList();
        private TimelineOrigin timelineOrigin;
    }

    /** 同一场录像的候选起点；旧任务未携带该事实时保持未知。 */
    @Getter
    public static final class TimelineOrigin {
        private final String recordingId;
        private final double offset;
        public TimelineOrigin(String recordingId, double offset) {
            if (recordingId == null || recordingId.trim().isEmpty() || !Double.isFinite(offset) || offset < 0) {
                throw new IllegalArgumentException("Invalid highlight source timeline");
            }
            this.recordingId = recordingId;
            this.offset = offset;
        }
    }

    /** 仅保留候选覆盖的原 recorder 弹幕；second 已转换到候选媒体时间。 */
    @Data
    public static class ChatLine {
        private String candidateId;
        private ChatTimeBasis timeBasis;
        private double second;
        private String text;
    }

    /** 观战等不允许输出为本人操作的区间。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BlockedInterval {
        private double start;
        private double end;
    }
}
