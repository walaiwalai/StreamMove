package com.sh.engine.processor.plugin.highlight.lol;

import com.sh.engine.model.highlight.core.GameFrameDetection.HealthBar;
import com.sh.engine.model.highlight.core.GameFrameDetection.HealthBars;
import com.sh.engine.model.highlight.core.GameFrameDetection.LolFrameDetection;
import com.sh.engine.model.highlight.core.HighlightEvidence.Combat;
import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.model.highlight.core.HighlightEvidence.LifeObservation;
import com.sh.engine.model.highlight.core.HighlightEvidence.LifeState;
import com.sh.engine.processor.plugin.highlight.RemoteHighlightRules;

import java.util.ArrayList;
import java.util.List;

/** 血条只解释已确认战果附近的处境。无击杀时仅允许有完整脱险过程的独立候选。 */
final class LolCombat {
    private static final double MELEE = 180, NEAR = 420, SUPPORT = 650;
    private static final double LOOKBACK = 20, CONTACT_GAP = 6, SURVIVAL = 5, DENSE_GAP = 1.2;
    private static final double DAMAGE = .06, DAMAGE_GAP = 3;
    private static final int MIN_HITS = 2, DEATH_LABEL_HOLD_SECONDS = 1;
    private static final double CRITICAL = .10, LOW = .15, DISADVANTAGE = .35;
    private static final double HEALTHY = .8, THREAT_HEALTH = .4, ESCAPE_DAMAGE = .1;
    private static final double BASE_POWER = .3, HEALTH_POWER = .7, PRESSURE_THRESHOLD = 2;
    private static final double NEAR_WEIGHT = .7, SUPPORT_WEIGHT = .3;
    private static final double SCREEN_WIDTH = 1920, SCREEN_HEIGHT = 1080;
    private static final int PRESSURE = 16, GROUP = 14, EXTREME = 18, DUEL = 10;
    private static final double SAMPLE_TOLERANCE = .08, GROUP_SECONDS = 2;
    private static final int COUNTER_KILL = 26, REVERSAL = 20, OUTNUMBERED = 22;
    private static final int TRADE_COST = 10, EASY_KILL_COST = 8;
    private final List<Sample> samples = new ArrayList<>();
    private final List<LifeObservation> observations = new ArrayList<>();
    private final boolean sparse;

    /** 换局、阵亡和长时间断帧切断同一段战斗。死亡计时优先于正血量。 */
    LolCombat(List<Frame> frames, List<Event> events, boolean sparse) {
        this.sparse = sparse;
        double deadUntil = -1, previous = -1;
        int life = 0, next = 0;
        for (Frame frame : frames) {
            double at = frame.getPts();
            if (at <= previous) { continue; }
            LolFrameDetection row = (LolFrameDetection) frame.getDetection();
            while (next < events.size() && events.get(next).getFirstSeen() <= at) {
                Event event = events.get(next++);
                if ("boundary".equals(event.getKind())) { life++; deadUntil = -1; }
                if (event.getDeltaDeaths() != null && event.getDeltaDeaths() > 0) { life++; }
            }
            if (at - previous > (sparse ? CONTACT_GAP : DENSE_GAP)) { life++; }
            previous = at;
            Integer countdown = row.getRespawnSeconds();
            boolean dead = Boolean.TRUE.equals(row.getDead());
            if (dead) { deadUntil = Math.max(deadUntil, at + (countdown == null ? DEATH_LABEL_HOLD_SECONDS : countdown)); }
            dead |= at < deadUntil || Integer.valueOf(0).equals(row.getHealth());
            if (dead) { life++; }
            if (dead || row.getHealth() != null) {
                observations.add(new LifeObservation(at, row.getHealth(), row.getMaxHealth(), countdown,
                        dead ? LifeState.DEAD : LifeState.ALIVE));
            }
            samples.add(new Sample(at, life, row, dead));
        }
    }

    List<LifeObservation> observations() { return observations; }

    /** 按时间顺序绑定战果。只在战斗结束后另行追加独立脱险，避免给同一击杀重复计分。 */
    void annotate(List<Event> events) {
        int index = 0;
        for (Event event : events) {
            if (!event.isEligibleSelf() || event.getDeltaKills() == null) { continue; }
            while (index < samples.size() && samples.get(index).at < event.getFirstSeen()) { index++; }
            if (index == samples.size()) { break; }
            Sample current = samples.get(index);
            boolean traded = event.getDeltaDeaths() > 0;
            // 只用上一次确认未涨 KDA 及之前的敌我血条，空读期间新入画的敌人也不能反推。
            int last = index - 1;
            while (last >= 0 && samples.get(last).at > event.getLastAbsent()) { last--; }
            if (last < 0 || samples.get(last).life != samples.get(index - 1).life
                    || current.at - samples.get(index - 1).at > (sparse ? CONTACT_GAP : DENSE_GAP)) { continue; }
            Combat fight = summarize(last, current.at);
            if (fight == null && !sparse && event.getDeltaKills() > 0 && last == index - 1 && !traded && current.alive) {
                fight = ongoingDamage(index);
            }
            if (fight == null) { continue; }
            if (event.getDeltaKills() > 0) {
                assess(fight, index, traded);
            }
            event.setCombat(fight);
        }
        escapes(events);
    }

    /** 最近一段可见接战期间的压力峰、生命低点和起手画面。只比较同一帧双方状态。 */
    private Combat summarize(int last, double result) {
        Sample anchor = samples.get(last);
        Sample peak = null, low = null;
        double contact = result, start = result, hit = Double.NaN;
        Combat fight = new Combat();
        for (int i = last; i >= 0; i--) {
            Sample row = samples.get(i);
            if (row.life != anchor.life || contact - row.at > CONTACT_GAP || result - row.at > LOOKBACK) { break; }
            if (row.enemies == 0) { continue; }
            contact = row.at;
            start = row.at;
            if (i > 0 && row.hitSince(samples.get(i - 1))) { hit = row.at; }
            if (low == null || row.hp < low.hp) { low = row; }
            if (result - row.at > CONTACT_GAP) { continue; }
            if (peak == null || row.points > peak.points || row.points == peak.points && row.pressure > peak.pressure) {
                peak = row;
            }
            if (row.at >= result) { continue; }
            fight.setExtreme(fight.isExtreme() || row.hp <= LOW && row.maxEnemy >= THREAT_HEALTH);
            fight.setReversal(fight.isReversal() || row.maxEnemy - row.hp >= DISADVANTAGE);
            if (!sparse && row.outnumbered() && sustained(i, last)) { fight.setOutnumbered(true); }
        }
        if (peak == null) { return null; }
        // 长时间对线不等于持续交手。优先从首次本人受击、受压或低点开始。
        fight.setStart(Double.isNaN(hit) ? start : Math.min(hit, Math.min(peak.at, low.at)));
        describe(fight, peak, low);
        fight.setPressurePoints(peak.points);
        return fight;
    }

    /** 近身后持续受击到低血，允许保护过程；较早的接战仅做画面锚点，不据此加分。 */
    private Combat ongoingDamage(int index) {
        Sample result = samples.get(index);
        if (result.hp > LOW) { return null; }
        double hit = result.at;
        int hits = 0;
        for (int i = index - 1; i >= 0; i--) {
            Sample row = samples.get(i);
            if (row.life != result.life || !row.alive || hit - row.at > DAMAGE_GAP + SAMPLE_TOLERANCE || result.at - row.at > LOOKBACK) { break; }
            if (samples.get(i + 1).hitSince(row)) { hits++; hit = row.at; }
            if (row.enemies > 0 && hits >= MIN_HITS) {
                Combat fight = new Combat();
                fight.setStart(row.at);
                describe(fight, row, result);
                return fight;
            }
        }
        return null;
    }

    /** 人数和双方血量来自同一可见帧，本人最低点则可落在后续交战中。 */
    private void describe(Combat fight, Sample peak, Sample low) {
        fight.setLowAt(low.at);
        fight.setMinHealth(low.hp);
        fight.setPeakAt(peak.at);
        fight.setSelfHealth(peak.hp);
        fight.setEnemyHealth(peak.maxEnemy > 0 ? peak.maxEnemy : null);
        fight.setEnemies(peak.enemies);
        fight.setAllies(peak.allies);
        fight.setPressureLowerBound(Math.round(peak.pressure * 100) / 100.0);
    }

    /** 只用连续的精审帧确认少打多，不把两次稀疏截图之间的空档算作持续时间。 */
    private boolean sustained(int first, int last) {
        for (int i = first + 1; i <= last; i++) {
            Sample row = samples.get(i);
            if (!row.outnumbered()) { return false; }
            if (row.at - samples.get(first).at >= GROUP_SECONDS - SAMPLE_TOLERANCE) { return true; }
        }
        return false;
    }

    /** 反杀要等本人存活证据，人数压力不等于确切的单杀归属。 */
    private void assess(Combat fight, int index, boolean traded) {
        Sample now = samples.get(index);
        if (traded || now.dead) {
            fight.setAdjustment(traded ? -TRADE_COST : -EASY_KILL_COST);
            return;
        }
        int end = survivalIndex(index);
        if (end >= 0) {
            fight.setSurvivalAt(samples.get(end).at);
            if (fight.isExtreme() || fight.isReversal()) { fight.setAdjustment(fight.isExtreme() ? COUNTER_KILL : REVERSAL); }
            if (fight.isOutnumbered()) { fight.setAdjustment(Math.max(OUTNUMBERED, fight.getAdjustment())); }
            for (int i = index; i <= end; i++) {
                Sample row = samples.get(i);
                if (row.hp < fight.getMinHealth()) {
                    fight.setLowAt(row.at);
                    fight.setMinHealth(row.hp);
                }
            }
        }
        if (fight.getPressurePoints() == 0 && fight.getMinHealth() >= HEALTHY && fight.getEnemies() == 1
                && fight.getEnemyHealth() != null && fight.getEnemyHealth() <= LOW) {
            fight.setAdjustment(fight.getAllies() >= 2 ? -TRADE_COST : -EASY_KILL_COST);
        }
    }

    /** 要求同一条命、HUD 正血量和死亡数一致。返回生还帧下标，证据中断时返回 -1。 */
    private int survivalIndex(int index) {
        Sample start = samples.get(index);
        if (!start.alive || start.hud.getDeaths() == null) { return -1; }
        for (int i = index + 1; i < samples.size(); i++) {
            Sample row = samples.get(i);
            if (!row.alive || row.hud.getDeaths() == null || row.conflictsWith(start)) { return -1; }
            if (row.at - start.at >= SURVIVAL - SAMPLE_TOLERANCE) { return i; }
        }
        return -1;
    }

    /** 真实受压后脱离交战，须看见本人仍在场且没有相邻击杀；一次低血过程只取一个结局。 */
    private void escapes(List<Event> events) {
        double previous = -LOOKBACK;
        for (int i = 0; i < samples.size(); i++) {
            Sample low = samples.get(i);
            if (low.at - previous < LOOKBACK || low.enemies == 0 || !low.alive || low.hp > CRITICAL) { continue; }
            int last = survivalIndex(i);
            if (last < 0 || !wasHit(i) || !disengaged(last)) { continue; }
            Sample end = samples.get(last);
            if (events.stream().anyMatch(event -> event.isEligibleSelf() && event.getFirstSeen() >= low.at - CONTACT_GAP
                    && event.getFirstSeen() <= end.at + CONTACT_GAP)) { continue; }
            Combat fight = summarize(i, low.at);
            fight.setEscape(true);
            fight.setSurvivalAt(end.at);
            Event escape = RemoteHighlightRules.event("low_health_escape", "self", "health", end.at, low.at);
            escape.setCombat(fight);
            escape.setOutcome(true);
            events.add(escape);
            previous = end.at;
        }
    }

    /** 不能把切镜或回城时独立出现的一帧残血当成脱险。 */
    private boolean wasHit(int index) {
        Sample low = samples.get(index);
        for (int i = index - 1; i >= 0; i--) {
            Sample row = samples.get(i);
            if (row.life != low.life || low.at - row.at > CONTACT_GAP) { break; }
            if (row.visible && row.hp - low.hp >= ESCAPE_DAMAGE) { return true; }
        }
        return false;
    }

    /** 精审确认连续两帧脱离，随后紧接着的再交手、阵亡或换局均否决脱险。 */
    private boolean disengaged(int index) {
        Sample end = samples.get(index);
        if (!end.visible || end.enemies > 0) { return false; }
        Sample prior = samples.get(index - 1);
        if (!sparse && (!prior.visible || prior.enemies > 0)) { return false; }
        for (int i = index + 1; i < samples.size(); i++) {
            Sample row = samples.get(i);
            if (row.at - end.at > CONTACT_GAP) { break; }
            if (row.conflictsWith(end) || row.enemies > 0) { return false; }
        }
        return true;
    }

    /** 只按屏幕距离估计局部压力，不以数组顺序推断英雄身份。 */
    private static final class Sample {
        private final double at;
        private final int life;
        private final LolFrameDetection hud;
        private final boolean dead, alive, visible;
        private double hp, maxEnemy, pressure;
        private int enemies, allies, points;

        private Sample(double at, int life, LolFrameDetection row, boolean dead) {
            this.at = at;
            this.life = life;
            this.dead = dead;
            this.hud = row;
            alive = !dead && row.getHealth() != null && row.getHealth() > 0 && row.getMaxHealth() != null;
            HealthBars bars = row.getHealthBars();
            visible = !dead && bars != null && bars.getSelf() != null && (alive || bars.getSelf().getHealthRatio() != null);
            if (alive) { hp = row.getHealth() / (double) row.getMaxHealth(); }
            if (!visible) { return; }
            if (!alive) { hp = bars.getSelf().getHealthRatio(); }
            double enemy = strength(row, bars.getEnemies(), true);
            double friendly = strength(row, bars.getAllies(), false);
            pressure = enemy / (BASE_POWER + HEALTH_POWER * hp + friendly);
            if (enemies == 0) { return; }
            if (maxEnemy - hp >= DISADVANTAGE) { points = DUEL; }
            if (outnumbered()) { points = GROUP; }
            if (pressure >= PRESSURE_THRESHOLD) { points = PRESSURE; }
            if (hp <= LOW || enemies >= 3 && allies == 0) { points = EXTREME; }
        }

        /** 未知敌方按最低战力、未知队友按最高战力，得到压力下界。 */
        private double strength(LolFrameDetection row, List<HealthBar> bars, boolean enemy) {
            HealthBar self = row.getHealthBars().getSelf();
            double sum = 0;
            for (HealthBar bar : bars) {
                double distance = Math.hypot((bar.getX() - self.getX()) * SCREEN_WIDTH / row.getWidth(),
                        (bar.getY() - self.getY()) * SCREEN_HEIGHT / row.getHeight());
                if (distance > SUPPORT) { continue; }
                Double ratio = bar.getHealthRatio();
                if (distance <= NEAR && enemy) {
                    enemies++;
                    if (ratio != null) { maxEnemy = Math.max(maxEnemy, ratio); }
                } else if (distance <= NEAR) { allies++; }
                double value = ratio != null ? ratio : enemy ? 0 : 1;
                sum += (distance <= MELEE ? 1 : distance <= NEAR ? NEAR_WEIGHT : SUPPORT_WEIGHT) * (BASE_POWER + HEALTH_POWER * value);
            }
            return sum;
        }

        /** 单帧战绩回退或死亡数矛盾不足以确认换局或阵亡，但足以否决生还推断。 */
        private boolean conflictsWith(Sample earlier) {
            return life != earlier.life || hud.getDeaths() != null && (!hud.getDeaths().equals(earlier.hud.getDeaths())
                    || hud.getKills() < earlier.hud.getKills() || hud.getAssists() < earlier.hud.getAssists());
        }

        /** 同一条命的两帧本人 HUD 均可读才计算显著掉血。 */
        private boolean hitSince(Sample earlier) {
            return earlier.life == life && earlier.alive && alive && earlier.hp - hp >= DAMAGE;
        }

        /** 暂只认本人近身无队友且同时面对至少两人的场面。 */
        private boolean outnumbered() { return enemies >= 2 && allies == 0; }
    }
}
