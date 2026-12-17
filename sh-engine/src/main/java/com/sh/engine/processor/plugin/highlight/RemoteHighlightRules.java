package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.model.highlight.core.HighlightEvidence.LifeObservation;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.processor.plugin.highlight.delta.DeltaRemoteHighlightRules;
import com.sh.engine.processor.plugin.highlight.lol.LolRemoteHighlightRules;
import com.sh.engine.processor.plugin.highlight.valorant.ValorantRemoteHighlightRules;
import java.util.*;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.BlockedInterval;
import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;

/** 游戏规则只解释各游戏的单帧观察；下载、审片和任务状态不进入这里。 */
public interface RemoteHighlightRules {
    /** 游戏身份决定精审规则，三角洲还需显式校验玩家身份。 */
    static RemoteHighlightRules forGame(HighlightGame game, String player) {
        switch (game) {
            case LOL: return new LolRemoteHighlightRules();
            case VALORANT: return new ValorantRemoteHighlightRules();
            case DELTA: return new DeltaRemoteHighlightRules(player);
            default: throw new IllegalArgumentException("Unsupported highlight game");
        }
    }

    String instructions();

    /** 精审和粗筛共用同一份事件语义，稀疏观察只放宽有旁证的 KDA 中间跳值。 */
    default HighlightEvidence interpret(List<Frame> frames) {
        return observe(frames, false);
    }

    HighlightEvidence observe(List<Frame> frames, boolean sparse);

    /** 只从本人有效 HUD 读数提取压力边沿和恢复；间断或死亡后清空残血依据。 */
    static void healthEvents(List<Event> events, List<LifeObservation> life) {
        LifeObservation last = null;
        double low = -100, recovery = -1, pressure = -100;
        for (LifeObservation row : life) {
            double at = row.getPts();
            if (last != null && (at - last.getPts() > 8 || row.isDead())) {
                low = pressure = -100;
                recovery = -1;
                last = null;
            }
            if (row.getHealth() == null || row.isDead()) { continue; }
            double ratio = row.getHealth() / (double) row.getMaximumHealth();
            double before = last == null ? ratio : last.getHealth() / (double) last.getMaximumHealth();
            if (last != null && (ratio <= .25 && before > .25 || before - ratio >= .4)) {
                Event hit = event("health_drop", "self", "health", at, last.getPts());
                hit.setPressure(true);
                hit.setEligible(false);
                events.add(hit);
                pressure = at;
            }
            if (ratio <= .25 && at - pressure <= 8) { low = pressure = at; }
            if (ratio < .5 || ratio < before) { recovery = -1; }
            if (ratio >= .5 && at - low <= 12) {
                if (recovery < 0) { recovery = at; }
                if (at - recovery >= 3) {
                    Event escape = event("health_recovered", "self", "health", at, recovery);
                    escape.setOutcome(true);
                    escape.setEligible(false);
                    events.add(escape);
                    low = -100;
                }
            }
            last = row;
        }
    }

    /** 以变化时刻计分。重复目标只贡献一次，战斗后的确切代价才算结果。 */
    static HighlightEvidence evidence(List<Event> events, List<BlockedInterval> blocked, List<LifeObservation> life) {
        healthEvents(events, life);
        events.sort(Comparator.comparingDouble(Event::getFirstSeen));
        double combat = -100, pressure = -100, low = -100;
        int segment = 0;
        Map<String, Event> targets = new HashMap<>();
        for (Event row : events) {
            double at = row.getFirstSeen();
            if ("boundary".equals(row.getKind())) {
                segment++;
                combat = pressure = low = -100;
                targets.clear();
            }
            row.setSegment(segment);
            if ("health_drop".equals(row.getKind())) {
                pressure = at;
                if (life.stream().anyMatch(x -> x.getPts() == at && x.getHealth() != null
                        && x.getHealth() <= x.getMaximumHealth() * .25)) { low = at; }
            }
            if ("knockdown".equals(row.getKind()) || "defeat".equals(row.getKind())) {
                Event previous = targets.get(row.getTarget());
                boolean fresh = previous == null || at - previous.getLastSeen() > 30;
                if (row.isEligibleSelf() && (fresh || previous.isWeak())) {
                    row.setTargets(1);
                    targets.put(row.getTarget(), row);
                }
                if ("unknown".equals(row.getActor()) && fresh) {
                    row.setWeak(true);
                    targets.put(row.getTarget(), row);
                }
            } else if (row.isEligibleSelf() && row.getDeltaKills() != null) {
                row.setTargets(row.getDeltaKills());
            }
            if (row.getTargets() > 0 || row.isWeak()) { combat = at; }
            if (row.getTargets() > 0 && at - low <= 12) {
                row.setOutcome(true);
                low = -100;
            }
            if (row.getTargets() > 0 && at - pressure <= 8) { row.setPressure(true); }
            if (row.getDeltaDeaths() != null && row.getDeltaDeaths() > 0 && at - combat <= 24) {
                row.setOutcome(true);
                combat = -100;
            }
        }
        return new HighlightEvidence(events, blocked, life);
    }

    /** 记录某条 UI 提示的首次出现及上一缺席帧，不将其等同于动作发生时刻。 */
    static Event event(
            String kind,
            String actor,
            String target, double time,
            double previous) {
        Event event = new Event();
        event.setKind(kind);
        event.setActor(actor);
        event.setTarget(target);
        event.setFirstSeen(time);
        event.setLastAbsent(previous);
        event.setLastSeen(time);
        return event;
    }

    /** 同一主体、目标与类型的连续提示合并，避免多帧重复计数。 */
    static void append(List<Event> events, Event event) {
        for (int i = events.size() - 1; i >= 0; i--) {
            Event prior = events.get(i);
            if ("boundary".equals(prior.getKind())) { break; }
            // 同目标的击败提示必须沿用目标计数的去重窗口，击倒后击败仍是两种事件。
            int window = "defeat".equals(event.getKind()) ? 30 : 6;
            if (event.getFirstSeen() - prior.getLastSeen() > window) {
                continue;
            }
            if (Objects.equals(event.getKind(), prior.getKind())
                    && Objects.equals(event.getActor(), prior.getActor())
                    && Objects.equals(event.getTarget(), prior.getTarget())) {
                prior.setLastSeen(event.getLastSeen());
                if (event.isOutcome()) {
                    prior.setOutcome(true);
                    prior.setText(event.getText());
                }
                return;
            }
        }
        events.add(event);
    }

    /** 合并相邻屏蔽区间，保留观战事实的完整覆盖。 */
    static void block(List<BlockedInterval> blocked, double from, double to) {
        if (!blocked.isEmpty()) {
            BlockedInterval last = blocked.get(blocked.size() - 1);
            if (from <= last.getEnd() + 0.1) {
                last.setEnd(Math.max(last.getEnd(), to));
                return;
            }
        }
        blocked.add(new BlockedInterval(from, to));
    }
}
