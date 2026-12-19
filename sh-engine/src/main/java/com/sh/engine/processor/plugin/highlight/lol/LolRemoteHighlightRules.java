package com.sh.engine.processor.plugin.highlight.lol;

import com.sh.engine.model.highlight.lol.LOLHeroPositionEnum;
import com.sh.engine.model.highlight.core.GameFrameDetection.LolFrameDetection;
import com.sh.engine.processor.plugin.highlight.RemoteHighlightRules;

import java.util.*;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;

/** 英雄联盟依据同局稳定的 HUD 战绩变化取证。 */
public final class LolRemoteHighlightRules implements RemoteHighlightRules {
    private static final List<String> COMBO_LABELS = Arrays.asList("双杀", "三杀", "四杀", "五杀");
    private static final int MIN_COMBO_KILLS = 2;
    private static final int STABLE_KDA_SAMPLES = 2;
    private static final int MAX_KILL_OR_ASSIST_GAIN = 5, MAX_DEATH_GAIN = 2;

    @Override
    public String instructions() {
        return "游戏是英雄联盟。只评主播本人可见操作。KDA仅同局本人HUD内变化有效，助攻不等于击杀；"
                + "换局、计分板、回放与观战不能当本人事件。普通助攻或推塔不自动算精彩，需可见操作或局势反转。结合同段死亡、换人与自评判断结局；普通一换一或明显失误而无额外操作亮点不选，击杀播报不证明单杀或生还。全局友方被杀提示不是本人阵亡；只根据本组本人证据判断该操作，不混用其他路线的结果。"
                + "combat 是本人附近可见血条，allies 不含本人，pressureLowerBound 为估计压力下界。"
                + "极低血、血差和少打多是线索，不证明单杀、伤害归属或存活。结合画面确认操作和最终生死。"
                + "连续击杀以关键交手或起决定作用的中间一击为核心。action.evidenceIds 须包含核心帧、核心前后的过程图和可见结局，"
                + "包括交手后本人阵亡的画面，不能只在顶层 evidenceIds 或 endEvidenceId 引用结局。"
                + "LOW_HEALTH_OUTPLAY 看本人是否受击后在低血下主动反打并存活，不额外要求 MECHANICAL_OUTPLAY 的躲技或走位证据。"
                + "明显优势下收尾、击杀后才掉到低血均不证明残血反打。"
                + "无击杀的极限脱险须有受击、躲避和脱离危险的过程，血条消失不代表死亡。";
    }

    @Override
    public HighlightEvidence observe(List<Frame> frames, boolean sparse) {
        List<Event> events = new ArrayList<>();
        int[] stable = null, pending = null;
        int seen = 0;
        double onset = 0, previous = 0, lastStableSeen = 0, lastAbsent = 0;
        Integer clock = null;
        for (int i = 0; i < frames.size(); i++) {
            Frame frame = frames.get(i);
            if (i > 0 && frame.getPts() <= previous) { continue; }
            double time = frame.getPts();
            LolFrameDetection reading = (LolFrameDetection) frame.getDetection();
            if (reading.getKills() == null) {
                pending = null;
                seen = 0;
                previous = time;
                continue;
            }
            int[] current = {reading.getKills(), reading.getDeaths(), reading.getAssists()};
            if (stable != null && clock != null && reading.getGameTime() != null && clock - reading.getGameTime() >= 60) {
                // 连续两帧进入更早的游戏时间才重建基线，单帧误读不能制造换局。
                if (i + 1 >= frames.size() || !confirmsReset(frames.get(i + 1), clock)) {
                    pending = null;
                    previous = time;
                    continue;
                }
                events.add(RemoteHighlightRules.event("boundary", "unknown", "game", time, time));
                stable = pending = null;
                clock = null;
            } else if (stable != null && !validGain(stable, current)) {
                pending = null;
                previous = time;
                continue;
            }
            if (!Arrays.equals(current, pending)) {
                pending = current;
                seen = 1;
                onset = time;
                lastAbsent = lastStableSeen;
            } else {
                seen++;
            }
            boolean confirmed = seen >= STABLE_KDA_SAMPLES || sparse && corroborated(frames, i, stable, current);
            if (confirmed && !Arrays.equals(stable, pending)) {
                if (stable != null) {
                    appendGain(events, stable, pending, onset, lastAbsent);
                }
                stable = pending;
            }
            if (Arrays.equals(current, stable)) {
                lastStableSeen = time;
                if (reading.getGameTime() != null) { clock = reading.getGameTime(); }
            }
            previous = time;
        }
        LolCombat combat = new LolCombat(frames, events, sparse);
        combat.annotate(events);
        appendComboNotices(frames, events);
        return RemoteHighlightRules.evidence(events, Collections.emptyList(), combat.observations());
    }

    /** 下一帧也要比旧局时钟早至少一分钟，才确认换局。 */
    private boolean confirmsReset(Frame frame, int clock) {
        LolFrameDetection next = (LolFrameDetection) frame.getDetection();
        return next.getGameTime() != null && clock - next.getGameTime() >= 60;
    }

    /** 粗采样用下一帧的单调读数或同帧本人战报佐证短暂的中间值。 */
    private boolean corroborated(List<Frame> frames, int index, int[] stable, int[] current) {
        Frame frame = frames.get(index);
        LolFrameDetection row = (LolFrameDetection) frame.getDetection();
        if (stable != null && row.getKillFeed() != null && row.getKillFeed().stream().anyMatch(feed ->
                current[0] > stable[0] && feed.contains(LOLHeroPositionEnum.MYSELF_KILL.getLabelId())
                || current[2] > stable[2] && feed.contains(LOLHeroPositionEnum.MYSELF_ASSIST.getLabelId()))) { return true; }
        if (index + 1 == frames.size()) { return false; }
        Frame next = frames.get(index + 1);
        LolFrameDetection other = (LolFrameDetection) next.getDetection();
        return other.getKills() != null
                && next.getPts() > frame.getPts() && next.getPts() - frame.getPts() <= 12
                && validGain(current, new int[]{other.getKills(), other.getDeaths(), other.getAssists()});
    }

    /** 没有换局旁证的回退和异常跳值不能覆盖原基线。 */
    private boolean validGain(int[] before, int[] after) {
        return after[0] >= before[0] && after[0] - before[0] <= MAX_KILL_OR_ASSIST_GAIN
                && after[1] >= before[1] && after[1] - before[1] <= MAX_DEATH_GAIN
                && after[2] >= before[2] && after[2] - before[2] <= MAX_KILL_OR_ASSIST_GAIN;
    }

    /** 横幅是全局提示，只有连续本人 KDA 增量吻合才可用于标题。 */
    private static void appendComboNotices(List<Frame> frames, List<Event> events) {
        for (Frame frame : frames) {
            LolFrameDetection reading = (LolFrameDetection) frame.getDetection();
            if (reading.getCombo() == null) { continue; }
            String label = COMBO_LABELS.get(reading.getCombo() - MIN_COMBO_KILLS);
            Event notice = RemoteHighlightRules.event("combo_notice", "unknown", label, frame.getPts(), frame.getPts());
            notice.setEligible(false);
            notice.setComboSize(reading.getCombo());
            notice.setText(label);
            RemoteHighlightRules.append(events, notice);
        }
    }

    /** 同局稳定 KDA 保留正负结局；死亡事件不能作为精彩正证据，缺席边界不跨 OCR 缺口猜测。 */
    private static void appendGain(List<Event> events, int[] stable, int[] pending,
                                   double onset, double lastAbsent) {
        int kills = pending[0] - stable[0], deaths = pending[1] - stable[1];
        int assists = pending[2] - stable[2];
        if (onset - lastAbsent > 12) {
            if (kills > 0 || assists > 0) {
                Event weak = RemoteHighlightRules.event("uncertain_gain", "unknown", "KDA", onset, lastAbsent);
                weak.setWeak(true);
                events.add(weak);
            }
            return;
        }
        Event event =
                RemoteHighlightRules.event(
                        kills > 0 ? "self_kda_kill_gain" : assists > 0 ? "self_kda_assist_gain" : "self_kda_death_gain",
                        "self",
                        Arrays.toString(pending),
                        onset,
                        lastAbsent);
        event.setText(Arrays.toString(stable) + " -> " + Arrays.toString(pending));
        event.setDeltaKills(kills);
        event.setDeltaAssists(assists);
        event.setDeltaDeaths(deaths);
        event.setEligible(kills > 0 || assists > 0);
        events.add(event);
    }
}
