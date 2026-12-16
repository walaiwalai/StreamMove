package com.sh.engine.processor.plugin.highlight.valorant;

import com.sh.engine.model.highlight.core.GameFrameDetection.ValorantFrameDetection;
import com.sh.engine.model.highlight.core.GameFrameDetection.FeedRow;
import com.sh.engine.processor.plugin.highlight.RemoteHighlightRules;

import java.util.*;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;

/** 按同一视角合并已分行的战报，跨帧去重只在本次候选内执行。 */
public final class ValorantRemoteHighlightRules implements RemoteHighlightRules {
    private static final double FEED_SECONDS = 6;
    private static final double BOARD_LOOKBACK_SECONDS = 10;
    private static final int PORTRAIT_HASH_DISTANCE = 10;
    private static final int ACE_KILLS = 5;
    private static final float MIN_CONFIDENCE = .75f;
    @Override
    public String instructions() {
        return "规则版本=valorant-feed-v9。游戏是无畏契约。结合第一人称HUD和左右战报核验本人；观战队友操作不能算主播。"
                + "ACE/队伍胜利不证明本人五杀。按同回合组织操作，保留第一个相关动作，剔除无关购买与等待。"
                + "也可保留本人画面与语音构成的完整搞笑反转，失败不必冒充精彩击杀；不能把队友语音认定为主播台词。";
    }

    @Override
    public HighlightEvidence observe(List<Frame> frames, boolean sparse) {
        List<Event> events = new ArrayList<>();
        List<BlockedInterval> blocked = new ArrayList<>();
        List<LifeObservation> life = new ArrayList<>();
        ValorantFrameDetection last = null;
        Integer score = null;
        boolean active = false, dead = false, countdown = false;
        double previous = 0, activeAt = Double.NEGATIVE_INFINITY;
        for (int index = 0; index < frames.size(); index++) {
            Frame frame = frames.get(index);
            double time = frame.getPts();
            ValorantFrameDetection detection = (ValorantFrameDetection) frame.getDetection();
            Integer current = score(detection);
            boolean changed = score != null && current != null && !current.equals(score);
            boolean nextRound = changed && current == score + 1;
            boolean end = changed && (nextRound && detection.getRoundResult() != null || index + 1 < frames.size()
                    && current.equals(score((ValorantFrameDetection) frames.get(index + 1).getDetection())));
            if (score == null || end) { score = current; }
            boolean spectator = Boolean.TRUE.equals(detection.getSpectating());
            if (spectator || dead) {
                RemoteHighlightRules.block(blocked, previous, time + 1);
                if (spectator && !dead) { events.add(RemoteHighlightRules.event("boundary", "unknown", "spectator", time, previous)); }
                dead = true;
                active = countdown = false;
            } else {
                boolean progress = Boolean.TRUE.equals(detection.getDefusing());
                boolean spike = progress || last != null && Boolean.TRUE.equals(last.getSpikePlanted())
                        && Boolean.TRUE.equals(detection.getSpikePlanted()) && time - previous <= 8;
                boolean late = !active && !end && last != null && detection.getSecondsLeft() != null
                        && detection.getSecondsLeft() <= 10 && last.getSecondsLeft() != null
                        && last.getSecondsLeft() > detection.getSecondsLeft()
                        && Math.abs(last.getSecondsLeft() - detection.getSecondsLeft() - time + previous) <= 2;
                boolean newDefuser = progress && (last == null || !Boolean.TRUE.equals(last.getDefusing())
                        || !Objects.equals(last.getDefuseActor(), detection.getDefuseActor()));
                if (newDefuser || spike && !active || late && !countdown) {
                    Event objective = RemoteHighlightRules.event(progress ? "defusing" : spike ? "planted" : "countdown",
                            progress ? Objects.toString(detection.getDefuseActor(), "unknown") : "round", "spike", time, previous);
                    objective.setPressure(true);
                    events.add(objective);
                }
                countdown |= late;
                active |= spike;
                if (!sparse && !end && detection.getRepeatKills() != null && Integer.valueOf(0).equals(detection.getEnemyAlive())) {
                    confirmRevival(frames, index, events);
                }
                LifeState state = appendRows(events, detection, time, previous, active || countdown);
                dead = state == LifeState.DEAD;
                activeAt = observeLife(life, frame, state, activeAt);
                if (Boolean.TRUE.equals(detection.getAce())) {
                    appendAce(events, detection, time, previous);
                }
                if (end && nextRound && active) {
                    Event outcome = RemoteHighlightRules.event("round_result", "round", "spike", time, previous);
                    outcome.setOutcome(true);
                    outcome.setPressure(true);
                    outcome.setText(roundResult(last, detection));
                    events.add(outcome);
                }
            }
            if (end) {
                events.add(RemoteHighlightRules.event("boundary", "round", "score", time, time));
                active = dead = countdown = false;
                activeAt = Double.NEGATIVE_INFINITY;
            }
            last = end || dead ? null : detection;
            previous = time;
        }
        ValorantEventDeduplicator.suppressAmbiguousFragments(events);
        if (!sparse) { mergeRevivalRows(events); }
        return RemoteHighlightRules.evidence(events, blocked, life);
    }

    /** 结算大字可能晚于比分。只在双方比分完整且仅己方加一时确认胜利，冲突则放弃。 */
    private String roundResult(ValorantFrameDetection last, ValorantFrameDetection current) {
        String label = current.getRoundResult();
        if (last == null || score(last) == null) { return label; }
        boolean won = current.getOurScore() == last.getOurScore() + 1 && current.getEnemyScore().equals(last.getEnemyScore());
        if (won) { return "失败".equals(label) || "落败".equals(label) ? null : "获胜"; }
        return "获胜".equals(label) || "胜利".equals(label) ? null : label;
    }

    /** 阵亡行覆盖残留血量。正血量还需本人执行拆包，或本人战报和仍有存活队员相互印证。 */
    private double observeLife(List<LifeObservation> life, Frame frame, LifeState state, double activeAt) {
        ValorantFrameDetection hud = (ValorantFrameDetection) frame.getDetection();
        Integer hp = hud.getHealth();
        double time = frame.getPts();
        // 零血只否决当前帧；只有确认的本人阵亡战报才屏蔽后续视角。
        if (state == LifeState.DEAD || Integer.valueOf(0).equals(hp)) {
            life.add(new LifeObservation(time, hp, hp == null ? null : 100, null, LifeState.DEAD));
            return Double.NEGATIVE_INFINITY;
        }
        if (hp == null) { return Double.NEGATIVE_INFINITY; }
        boolean defusing = Boolean.TRUE.equals(hud.getDefusing()) && "self".equals(hud.getDefuseActor());
        if (Integer.valueOf(0).equals(hud.getOurAlive())) {
            activeAt = Double.NEGATIVE_INFINITY;
        } else if (defusing || state == LifeState.ALIVE) {
            activeAt = time;
        }
        life.add(LifeObservation.duringAction(time, hp, 100, activeAt));
        return activeAt;
    }

    /** 清场时同屏已逐行核实本人和总数，保留原始战报，但不再按可能漂移的名字重复计分。 */
    private void mergeRevivalRows(List<Event> events) {
        for (Event chain : events) {
            if (chain.getEnemyAliveBefore() == null) { continue; }
            for (Event row : events) {
                if (row.getFirstSeen() <= chain.getLastAbsent()) { continue; }
                if ("boundary".equals(row.getKind()) || row.getFirstSeen() > chain.getFirstSeen() + FEED_SECONDS) { break; }
                if ("self_kill_feed".equals(row.getKind())) {
                    row.setEligible(false);
                    row.setDeltaKills(0);
                }
            }
        }
    }

    /** 同回合先看到复活，再看到夹住复活行的本人战报。人数与清场结果必须支持同屏计数。 */
    private void confirmRevival(List<Frame> frames, int index, List<Event> events) {
        Frame frame = frames.get(index);
        ValorantFrameDetection now = (ValorantFrameDetection) frame.getDetection();
        double at = frame.getPts();
        double limit = at - BOARD_LOOKBACK_SECONDS;
        for (int i = events.size() - 1; i >= 0; i--) {
            Event prior = events.get(i);
            if (prior.getFirstSeen() < limit) { break; }
            if (prior.getEnemyAliveBefore() != null) { return; }
            if ("boundary".equals(prior.getKind())) {
                limit = prior.getFirstSeen();
                break;
            }
        }
        boolean revived = false;
        for (int i = index - 1; i >= 0 && frames.get(i).getPts() > limit; i--) {
            Frame earlier = frames.get(i);
            ValorantFrameDetection hud = (ValorantFrameDetection) earlier.getDetection();
            if (Boolean.TRUE.equals(hud.getSpectating()) || hud.getRoundResult() != null
                    || score(now) != null && score(hud) != null && !score(now).equals(score(hud))) { return; }
            if (hud.getReviveHash() != null) {
                if (at - earlier.getPts() > FEED_SECONDS || Long.bitCount(hud.getReviveHash() ^ now.getReviveHash()) > PORTRAIT_HASH_DISTANCE) { return; }
                revived = true;
                continue;
            }
            if (!revived || hud.getEnemyAlive() == null) { continue; }
            if (hud.getEnemyAlive() != now.getRepeatKills() - 1) { return; }
            Event chain = RemoteHighlightRules.event("revive_chain", "self", "opponent", at, earlier.getPts());
            chain.setEnemyAliveBefore(hud.getEnemyAlive());
            chain.setDeltaKills(now.getRepeatKills());
            chain.setPressure(true);
            events.add(chain);
            return;
        }
    }

    /** 比分缺任意一侧时不能判断已经换回合。 */
    private Integer score(ValorantFrameDetection row) {
        return row.getOurScore() == null || row.getEnemyScore() == null ? null : row.getOurScore() + row.getEnemyScore();
    }

    /** 王牌横幅仍要在同回合核实五次本人战果。 */
    private void appendAce(List<Event> events, ValorantFrameDetection detection, double time, double previous) {
        boolean own = Boolean.TRUE.equals(detection.getSelfAce());
        Event result = RemoteHighlightRules.event("combo_notice", own ? "self" : "unknown", "round", time, previous);
        result.setComboSize(ACE_KILLS);
        result.setEligible(own);
        result.setText("王牌精锐");
        result.setTimingMeaning("round_result");
        RemoteHighlightRules.append(events, result);
    }

    /** 同屏同名记录按出现序号分别跟踪，缺失或未归属的战报不补人数。 */
    private LifeState appendRows(List<Event> events, ValorantFrameDetection detection, double time, double previous, boolean pressure) {
        boolean dead = false;
        int before = events.size();
        for (FeedRow row : detection.getKillFeed()) {
            if (row.getConfidence() < MIN_CONFIDENCE) { continue; }
            boolean kill = "我".equals(row.getKiller());
            String target = kill ? row.getVictim() : "self";
            Event event = RemoteHighlightRules.event(kill ? "self_kill_feed" : "self_death_feed", "self", target, time, previous);
            event.setText(row.getKiller() + " " + row.getVictim());
            if (kill) {
                event.setDeltaKills(1);
                event.setPressure(pressure);
            } else {
                dead = true;
                event.setDeltaDeaths(1);
                event.setEligible(false);
            }
            event.setRowHash(row.getRowHash());
            ValorantEventDeduplicator.appendFeed(events, event);
        }
        if (dead) { return LifeState.DEAD; }
        // 同一战报可能连续显示数秒，只有去重后新增的一行能佐证这一帧。
        return events.size() > before && detection.getOurAlive() != null && detection.getOurAlive() > 0
                ? LifeState.ALIVE : LifeState.UNKNOWN;
    }
}
