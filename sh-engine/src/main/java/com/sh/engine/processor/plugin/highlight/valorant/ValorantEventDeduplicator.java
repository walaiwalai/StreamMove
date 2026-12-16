package com.sh.engine.processor.plugin.highlight.valorant;

import com.sh.engine.model.highlight.core.HighlightEvidence.Event;

import java.util.List;

/**
 * 在单个源视频内，根据 OCR 文字和击杀行图像指纹去除持续显示的重复事件。
 */
class ValorantEventDeduplicator {
    private static final int DUPLICATE_WINDOW_SECONDS = 5;
    private static final double FRAGMENT_GAP_SECONDS = 1.1;
    private static final double MIN_TEXT_SIMILARITY = 0.70;
    private static final double MAX_HASH_DISTANCE = 0.35;

    /** 精审按同帧可见条数合并持续战报；短暂漏识别不重计，同目标同时两条仍保留复活后的再次击杀。 */
    static void appendFeed(List<Event> events, Event observation) {
        for (int i = events.size() - 1; i >= 0; i--) {
            Event prior = events.get(i);
            // 结算后战报仍会短暂停留，不能把原行重复记给下一回合。
            if ("boundary".equals(prior.getKind()) && !"score".equals(prior.getTarget())) { break; }
            double gap = observation.getFirstSeen() - prior.getLastSeen();
            if (gap < 0 || gap > DUPLICATE_WINDOW_SECONDS || !prior.getKind().equals(observation.getKind())
                    || !prior.getActor().equals(observation.getActor()) || !sameRow(prior, observation)) {
                continue;
            }
            if (gap > 0) {
                prior.setLastSeen(observation.getLastSeen());
                return;
            }
        }
        events.add(observation);
    }

    /** 单帧残缺名紧邻唯一稳定完整名且未同帧出现时，不足以证明新增击杀；保留原观察供审片。 */
    static void suppressAmbiguousFragments(List<Event> events) {
        for (Event fragment : events) {
            if (fragment.getDeltaKills() == null || fragment.getDeltaKills() != 1
                    || fragment.getFirstSeen() != fragment.getLastSeen()) { continue; }
            int matches = 0;
            for (Event complete : events) {
                if (!complete.getKind().equals(fragment.getKind()) || !complete.getActor().equals(fragment.getActor())
                        || complete.getFirstSeen() == complete.getLastSeen()
                        || complete.getTarget().length() <= fragment.getTarget().length()) { continue; }
                double gap = Math.max(complete.getFirstSeen() - fragment.getLastSeen(),
                        fragment.getFirstSeen() - complete.getLastSeen());
                if (gap > 0 && gap <= FRAGMENT_GAP_SECONDS
                        && (complete.getTarget().startsWith(fragment.getTarget())
                        || complete.getTarget().endsWith(fragment.getTarget()))) { matches++; }
            }
            if (matches == 1) {
                fragment.setDeltaKills(0);
                fragment.setEligible(false);
            }
        }
    }

    /** 文字完全相同，或文字与行指纹同时吻合，才把两次观察当成同一行。 */
    static boolean sameRow(Event prior, Event row) {
        if (prior.getTarget().equals(row.getTarget())) { return true; }
        return prior.getRowHash() != null && row.getRowHash() != null
                && hashDistance(prior.getRowHash(), row.getRowHash()) <= MAX_HASH_DISTANCE
                && textSimilarity(prior.getTarget(), row.getTarget()) >= MIN_TEXT_SIMILARITY;
    }

    private static double hashDistance(long first, long second) {
        return Long.bitCount(first ^ second) / 64.0;
    }

    private static double textSimilarity(String first, String second) {
        if (first.equals(second)) {
            return 1.0;
        }
        if (first.isEmpty() || second.isEmpty()) {
            return 0.0;
        }
        int[] previous = new int[second.length() + 1];
        for (int j = 0; j <= second.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= first.length(); i++) {
            int[] current = new int[second.length() + 1];
            current[0] = i;
            for (int j = 1; j <= second.length(); j++) {
                int replaceCost = first.charAt(i - 1) == second.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(
                        Math.min(current[j - 1] + 1, previous[j] + 1),
                        previous[j - 1] + replaceCost);
            }
            previous = current;
        }
        return 1.0 - previous[second.length()] / (double) Math.max(first.length(), second.length());
    }

}
