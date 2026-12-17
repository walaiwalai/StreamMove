package com.sh.engine.processor.plugin.highlight.delta;

import com.sh.engine.model.highlight.core.GameFrameDetection.DeltaFrameDetection;
import com.sh.engine.model.highlight.core.GameFrameDetection.Notice;
import com.alibaba.fastjson.JSON;
import com.sh.engine.processor.plugin.highlight.RemoteHighlightRules;

import java.util.*;
import java.util.regex.*;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;

/** A center notice is never attributed to the streamer without HUD AND feed identity evidence. */
public final class DeltaRemoteHighlightRules implements RemoteHighlightRules {
    private static final double RESULT_SETTLE_SECONDS = 2;
    private static final int STABLE_HUD_SAMPLES = 2;
    private static final int HUD_GAP_SECONDS = 8;
    private static final double ISOLATED_HEALTH_RATIO = .25;
    private static final Pattern ID = Pattern.compile("玩家[^0-9]{0,5}([0-9]{2,6})");
    private static final Pattern NAME = Pattern.compile("(?=.*\\p{L})[\\p{L}\\p{N}_#·.-]{2,32}");
    private final String expectedPlayer;

    /** driver 粗筛允许未知主体召回；task 必须使用任务快照提供的已核实身份。 */
    public DeltaRemoteHighlightRules() { this(null); }

    /** 主体不从候选首帧建立，避免从观战开始的素材把队友认作主播。 */
    public DeltaRemoteHighlightRules(String playerName) {
        expectedPlayer = playerName == null ? null : identity(playerName);
        if (playerName != null && expectedPlayer == null) { throw new IllegalArgumentException("Invalid Delta player identity"); }
    }

    @Override
    public String instructions() {
        return "规则版本=delta-operator-v7。登记昵称=" + JSON.toJSONString(expectedPlayer)
                + "。游戏是三角洲行动。匿名编号随局变化，selfId是当前操作界面核对过的身份。灭队是队伍战果，不等于本人独自消灭整队。战斗亮点只认主播本人击倒或击败真实玩家的操作。击倒不是淘汰，助攻不是本人击败，"
                + "NPC不算玩家。中心提示属于当前视角；必须核对本人HUD、战报执行者、目标和观战对象。"
                + "等待救援、退出观战、观战名片或淘汰详情出现时，不把队友操作计给主播。背包数字不证明撤离收益。"
                + "救援、淘汰报告和跳转按钮只说明状态或可执行操作，不证明当前已切换到其他玩家视角，也不证明本人存活。"
                + "战斗必须核对本人HUD与战报，HUD缺失不证明本人操作，也不等于正在观战。"
                + "也可选择本人行动、物品互动与语音形成的完整搞笑反转；普通开箱、捡物资、弹幕起哄本身不算亮点。";
    }

    /** 观战、身份未知和本人操作分别处理；匿名身份只在本局连续操作界面内有效。 */
    @Override
    public HighlightEvidence observe(List<Frame> frames, boolean sparse) {
        List<Event> events = new ArrayList<>();
        List<BlockedInterval> blocked = new ArrayList<>();
        List<LifeObservation> life = new ArrayList<>();
        Perspective perspective = new Perspective();
        double previous = 0, activeAt = Double.NEGATIVE_INFINITY;
        boolean down = false;
        String result = null;
        for (int index = 0; index < frames.size(); index++) {
            Frame frame = frames.get(index);
            DeltaFrameDetection observation = (DeltaFrameDetection) frame.getDetection();
            String hud = identity(observation.getPlayerName());
            double time = frame.getPts();
            perspective.update(hud, observation, time, previous);
            if (perspective.self == null || perspective.spectating) {
                RemoteHighlightRules.block(blocked, previous, time + 1);
            }
            boolean ownHud = perspective.owns(hud);
            if (ownHud && Boolean.TRUE.equals(observation.getDowned()) && !down) {
                Event pressure = RemoteHighlightRules.event("downed", "self", "health", time, previous);
                pressure.setPressure(true);
                pressure.setEligible(false);
                events.add(pressure);
                down = true;
            }
            if (ownHud && down && Boolean.FALSE.equals(observation.getDowned())
                    && observation.getHealth() != null && observation.getHealth() > 0) {
                Event rescue = RemoteHighlightRules.event("rescued", "self", "health", time, previous);
                rescue.setOutcome(true);
                rescue.setPressure(true);
                rescue.setEligible(false);
                events.add(rescue);
                down = false;
            }
            if (observation.getResult() != null && !Boolean.TRUE.equals(observation.getSpectating())
                    && !observation.getResult().equals(result)) {
                result = observation.getResult();
                Frame settled = settledFrame(frames, index);
                Event end = RemoteHighlightRules.event("session_result", ownHud ? "self" : "unknown", result, settled.getPts(), previous);
                end.setText(result);
                end.setEliminationReason(((DeltaFrameDetection) settled.getDetection()).getEliminationReason());
                end.setEligible(false);
                if (ownHud && "棋差一着".equals(result)) { end.setDeltaDeaths(1); }
                // 观战后的结算只切分局次，不把别人的结果归入本人操作。
                if (!perspective.spectating) { events.add(end); }
                events.add(RemoteHighlightRules.event("boundary", "unknown", "session", settled.getPts(), settled.getPts()));
                down = false;
                perspective = new Perspective();
            }
            if (observation.getResult() == null && ownHud) { result = null; }
            boolean acting = appendNotices(events, frame, hud, perspective, previous);
            Integer health = observation.getHealth();
            if (ownHud && health != null && !life.isEmpty()
                    && !reliableHealth(frames, index, hud, life.get(life.size() - 1))) {
                health = null;
            }
            if (!ownHud || down || result != null || health == null || health == 0) {
                activeAt = Double.NEGATIVE_INFINITY;
            } else if (acting || Boolean.TRUE.equals(observation.getEvacuating())) {
                activeAt = time;
            }
            if (ownHud && health != null && result == null) {
                life.add(LifeObservation.duringAction(time, health, observation.getMaxHealth(), activeAt));
            }
            previous = time;
        }
        return RemoteHighlightRules.evidence(events, blocked, life);
    }

    /** 上限突增需相邻帧确认；正血量骤降后立即回到原值常是漏字，持续掉血和末帧保留。 */
    private static boolean reliableHealth(List<Frame> frames, int index, String hud, LifeObservation last) {
        Frame frame = frames.get(index);
        DeltaFrameDetection current = (DeltaFrameDetection) frame.getDetection();
        if (frame.getPts() - last.getPts() > HUD_GAP_SECONDS || current.getHealth() == 0) { return true; }
        boolean raised = current.getMaxHealth() > last.getMaximumHealth();
        if (!raised && current.getHealth() > last.getHealth() * ISOLATED_HEALTH_RATIO) { return true; }
        for (int i = index + 1; i < frames.size(); i++) {
            Frame next = frames.get(i);
            DeltaFrameDetection row = (DeltaFrameDetection) next.getDetection();
            if (next.getPts() - frame.getPts() > HUD_GAP_SECONDS || Boolean.TRUE.equals(row.getSpectating())
                    || row.getResult() != null || !hud.equals(identity(row.getPlayerName()))) { break; }
            if (raised) { return current.getMaxHealth().equals(row.getMaxHealth()); }
            if (next.getPts() - last.getPts() > HUD_GAP_SECONDS) { break; }
            if (current.getMaxHealth().equals(row.getMaxHealth())) { return row.getHealth() < last.getHealth(); }
        }
        return !raised;
    }

    /** 同一行同时确认本人身份和目标才可佐证操作；助攻和他人战报不证明当前存活。 */
    private boolean appendNotices(List<Event> events, Frame frame, String hud, Perspective perspective, double previous) {
        DeltaFrameDetection observation = (DeltaFrameDetection) frame.getDetection();
        boolean ownHud = perspective.owns(hud);
        boolean active = false;
        for (Notice notice : observation.getEvents()) {
            String target = identity(notice.getTarget());
            if (target == null || target.endsWith("士兵")) { continue; }
            // 无玩家编号也无战报的击败提示常来自 NPC，不能仅靠中心文字建立玩家战果。
            if ("defeat".equals(notice.getType()) && notice.getActor() == null && ids(notice.getTarget()).isEmpty()) { continue; }
            String actor = perspective.spectating ? "spectated" : "unknown";
            if (ownHud && hud.equals(identity(notice.getActor()))) { actor = "self"; }
            Event event = RemoteHighlightRules.event(notice.getType(), actor, target, frame.getPts(), previous);
            event.setText(notice.getText());
            if ("defeat".equals(notice.getType()) && notice.getText() != null && notice.getText().endsWith(" 灭队")) {
                event.setOutcome(!perspective.spectating);
            }
            event.setSelfId(perspective.self);
            event.setEligible(!perspective.spectating);
            if ("assist".equals(notice.getType()) && "self".equals(actor)) { event.setDeltaAssists(1); }
            if ("defeat".equals(notice.getType()) && "self".equals(actor) && ids(notice.getTarget()).size() == 1) {
                event.setDeltaKills(1);
            }
            int before = events.size();
            RemoteHighlightRules.append(events, event);
            if (events.size() > before && event.isEligibleSelf() && !"assist".equals(event.getKind())) { active = true; }
        }
        return active;
    }

    /** 结算界面渐显时只补读连续同名结算，记录实际读到原因的帧，不提前标注。 */
    private Frame settledFrame(List<Frame> frames, int index) {
        Frame first = frames.get(index);
        DeltaFrameDetection start = (DeltaFrameDetection) first.getDetection();
        if (start.getEliminationReason() != null) { return first; }
        for (int next = index + 1; next < frames.size(); next++) {
            Frame frame = frames.get(next);
            DeltaFrameDetection candidate = (DeltaFrameDetection) frame.getDetection();
            if (frame.getPts() - first.getPts() > RESULT_SETTLE_SECONDS || Boolean.TRUE.equals(candidate.getSpectating())
                    || !start.getResult().equals(candidate.getResult())) { break; }
            if (candidate.getEliminationReason() != null) { return frame; }
        }
        return first;
    }

    /** 匿名编号保持原协议；实名只接受 HUD/战报中的单个昵称，不从金额和其他纯数字建立身份。 */
    private static String identity(String text) {
        if (text == null) { return null; }
        List<String> anonymous = ids(text);
        if (anonymous.size() == 1) { return anonymous.get(0); }
        if (!anonymous.isEmpty()) { return null; }
        String name = text.replaceAll("\\s+", "");
        return NAME.matcher(name).matches() ? name : null;
    }

    /** 名字不符只能视作未知；观战控件优先，只有连续的本人操作栏能核定新身份。 */
    private final class Perspective {
        private String self = expectedPlayer;
        private String pending;
        private double lastSelfSeen;
        private int stable;
        private int controls;
        private boolean spectating;

        private boolean owns(String hud) {
            return !spectating && self != null && self.equals(hud);
        }

        /** 新身份按连续画面核定，已核实的临时身份只能由该玩家本人的 HUD 续期。 */
        private void update(String hud, DeltaFrameDetection row, double time, double previous) {
            boolean watching = Boolean.TRUE.equals(row.getSpectating());
            if (time - lastSelfSeen > HUD_GAP_SECONDS) { self = expectedPlayer; }
            if (watching || hud == null || !hud.equals(pending) || time - previous > HUD_GAP_SECONDS) {
                stable = controls = 0;
                pending = null;
            }
            if (watching) { spectating = true; return; }
            if (hud == null) { return; }
            pending = hud;
            stable++;
            if (row.isOperatorHud() && !Boolean.TRUE.equals(row.getDowned()) && row.getResult() == null) { controls++; }
            if (!spectating && controls >= STABLE_HUD_SAMPLES) { self = hud; }
            if (stable >= STABLE_HUD_SAMPLES && hud.equals(self)) { spectating = false; }
            if (owns(hud)) { lastSelfSeen = time; }
        }
    }

    /** 只提取明确匿名玩家标签；普通昵称交由 identity 校验，不从金额提取 ID。 */
    private static List<String> ids(String text) {
        List<String> result = new ArrayList<>();
        Matcher matcher = ID.matcher(text);
        while (matcher.find()) {
            result.add(matcher.group(1));
        }
        return result;
    }
}
