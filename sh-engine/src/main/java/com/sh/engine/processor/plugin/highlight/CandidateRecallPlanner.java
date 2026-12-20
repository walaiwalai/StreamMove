package com.sh.engine.processor.plugin.highlight;

import java.util.stream.Collectors;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.model.highlight.core.HighlightEvidence.Combat;
import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.processor.plugin.highlight.analysis.DanmakuCandidateRecall.Peak;
import com.sh.config.utils.DateUtil;
import com.sh.config.utils.FileStoreUtil;
import com.sh.config.utils.VideoFileUtil;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.model.highlight.core.HighlightEvidence.ChatTimeBasis;
import com.sh.engine.processor.plugin.highlight.analysis.*;
import com.sh.engine.constant.HighlightGame;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.time.DateTimeException;
import java.util.*;

/** driver 只召回候选，合并在整场时间轴上执行，因此上下文可跨分片。 */
@Component
@Slf4j
public class CandidateRecallPlanner {
    private static final int[] KILL_POINTS = {0, 14, 34, 48, 58};
    private static final int MIN_SCORE = 24;
    private static final int REACTION_SCORE = 12;
    private static final int MAX_WINDOW_SECONDS = 120;
    private static final int CANDIDATE_BUDGET_SECONDS = 600;
    private static final int CHAT_ONLY_SECONDS = 180;
    private static final int LEAD_SECONDS = 25;
    private static final int CHAT_TAIL_SECONDS = 10;
    private static final int GAME_TAIL_SECONDS = 15;
    private static final int SETTLEMENT_DELAY_SECONDS = 20;
    private static final int OUTCOME_POINTS = 18;
    private static final int REACTION_TAIL_SECONDS = 5;

    /** 按断流分段召回，弹幕只解析一次。英雄联盟对时失败时仅使用游戏画面。 */
    List<Window> recall(HighlightProcessContext context, List<SeiMediaClock.Source> sources,
                        List<Frame> samples, HighlightGame game, String player) throws IOException {
        Files.createDirectories(context.getWorkDirectory().toPath());
        RemoteHighlightRules rules = RemoteHighlightRules.forGame(game, player);
        List<Window> windows = new ArrayList<>();
        File chat = new File(context.getRecordPath(), "damaku.txt");
        ChatTimeBasis alignment = Files.notExists(chat.toPath(), LinkOption.NOFOLLOW_LINKS) ? ChatTimeBasis.NONE
                : sources.stream().allMatch(source -> source.getAnchors().isEmpty())
                ? ChatTimeBasis.RECORDER_RELATIVE : ChatTimeBasis.SEI;
        List<HighlightEvidence.ChatLine> rows = Collections.emptyList();
        if (alignment != ChatTimeBasis.NONE) {
            try {
                Long session = alignment == ChatTimeBasis.RECORDER_RELATIVE ? recorderSessionStart(context) : null;
                rows = DanmakuCandidateRecall.read(chat, sources, session);
            } catch (IOException error) {
                if (game != HighlightGame.LOL || !(error.getCause() instanceof DateTimeException)) { throw error; }
                log.warn("Ignoring unaligned chat for game-only recall: {}, reason: {}", chat, error.getMessage());
                alignment = ChatTimeBasis.NONE;
            }
        }
        List<Frame> frames = new ArrayList<>();
        SortedSet<Double> cuts = new TreeSet<>();
        double offset = 0;
        SeiMediaClock.Source previous = null;
        for (SeiMediaClock.Source source : sources) {
            cuts.addAll(source.boundaries(offset, previous));
            for (Frame frame : samples) {
                if (source.getVideo().getName().equals(frame.getImage()) && frame.getPts() < source.getDuration()) {
                    frames.add(new Frame(offset + frame.getPts(), frame.getImage(), frame.getDetection()));
                }
            }
            previous = source;
            offset += source.getDuration();
        }
        double start = 0;
        cuts.add(offset);
        for (double end : cuts) {
            if (end <= start) { continue; }
            List<Frame> local = new ArrayList<>();
            for (Frame frame : frames) {
                if (frame.getPts() >= start && frame.getPts() < end) { local.add(frame); }
            }
            List<Event> events = rules.observe(local, true).getEvents();
            windows.addAll(proposals(events, DanmakuCandidateRecall.peaks(rows, start, end), start, end));
            start = end;
        }
        log.info("Chat alignment selected, path: {}, timeBasis: {}", context.getRecordPath(), alignment);
        List<Window> selected = mergeAndLimit(windows);
        FileStoreUtil.saveAtomically(new File(context.getWorkDirectory(), "candidate-danmaku.json"),
                alignedChat(rows, selected));
        FileStoreUtil.saveAtomically(new File(context.getWorkDirectory(), "recall.json"), selected);
        FileStoreUtil.saveAtomically(new File(context.getWorkDirectory(), "clock.json"), sources);
        FileStoreUtil.saveAtomically(new File(context.getWorkDirectory(), "chat-alignment.json"), alignment);
        return selected;
    }

    /** 只有从 P01 开始的完整录制分片且日期有效时才返回会话起点，否则缺少可靠时钟。 */
    private Long recorderSessionStart(HighlightProcessContext context) {
        int index = 1;
        for (File video : context.getSourceVideos()) {
            if (!video.getName().matches("(?i)P[0-9]+\\.mp4")
                    || VideoFileUtil.getVideoIndex(video) != index++) {
                return null;
            }
        }
        String name = new File(context.getRecordPath()).getName();
        SimpleDateFormat format = new SimpleDateFormat(DateUtil.YYYY_MM_DD_HH_MM_SS_V2);
        format.setLenient(false);
        ParsePosition position = new ParsePosition(0);
        Date start = format.parse(name, position);
        return start != null && position.getIndex() == name.length() ? start.getTime() : null;
    }

    /** 只传交付区间的弹幕，换算为候选内时间。 */
    private List<HighlightEvidence.ChatLine> alignedChat(List<HighlightEvidence.ChatLine> rows, List<Window> windows) {
        List<HighlightEvidence.ChatLine> result = new ArrayList<>();
        for (int index = 0; index < windows.size(); index++) {
            Window window = windows.get(index);
            String id = String.format(Locale.ROOT, "c%03d", index + 1);
            for (HighlightEvidence.ChatLine row : rows) {
                if (row.getSecond() < window.start || row.getSecond() >= window.end) { continue; }
                HighlightEvidence.ChatLine chat = new HighlightEvidence.ChatLine();
                chat.setCandidateId(id);
                chat.setSecond(row.getSecond() - window.start);
                chat.setText(row.getText());
                chat.setTimeBasis(row.getTimeBasis());
                result.add(chat);
            }
        }
        result.sort(Comparator.comparing(HighlightEvidence.ChatLine::getCandidateId)
                .thenComparingDouble(HighlightEvidence.ChatLine::getSecond));
        return result;
    }

    /** 先独立评价各个变化点和反应峰。延迟的第二次反应只能扩大上下文。 */
    static List<Window> proposals(List<Event> events, List<Peak> peaks, double start, double end) {
        List<Window> windows = new ArrayList<>();
        for (Peak peak : peaks) {
            if (peak.getScore() < DanmakuCandidateRecall.STRONG_REACTION) { continue; }
            double center = peak.getSecond();
            // 观众可能在结算画面出现前就开始反应。保留结局供精审，不推断击杀或死亡归属。
            OptionalDouble result = events.stream().filter(event -> "session_result".equals(event.getKind()))
                    .mapToDouble(Event::getFirstSeen).filter(at -> at >= center && at <= center + SETTLEMENT_DELAY_SECONDS)
                    .findFirst();
            int outcome = result.isPresent() ? OUTCOME_POINTS : 0;
            double tail = Math.max(center + CHAT_TAIL_SECONDS, result.orElse(center) + REACTION_TAIL_SECONDS);
            Window window = new Window(Math.max(start, center - LEAD_SECONDS), Math.min(end, tail),
                    peak.getScore() + outcome, result.isPresent() ? "session_result" : "danmaku");
            window.gameScore = outcome;
            result.ifPresent(window.events::add);
            window.anchor = center;
            window.reactions.add(Math.min(center, end));
            window.segmentStart = start;
            windows.add(window);
        }
        List<Event> changes = events.stream().filter(Event::isChange).collect(Collectors.toList());
        int left = 0;
        for (int right = 0; right < changes.size(); right++) {
            Event current = changes.get(right);
            double b = current.getFirstSeen();
            if (right + 1 < changes.size() && changes.get(right + 1).getFirstSeen() == b) { continue; }
            while (b - changes.get(left).getFirstSeen() > 24 || changes.get(left).getSegment() != current.getSegment()) { left++; }
            addGameWindow(windows, changes.subList(left, right + 1), peaks, start, end);
        }
        // 先看完整的游戏候选，避免给已经覆盖的阵亡重复加分。纯弹幕窗口可能缺少事前铺垫。
        for (Event event : events) {
            if (!"self_kda_death_gain".equals(event.getKind()) || !"self".equals(event.getActor())
                    || event.isChange() || event.getDeltaDeaths() == null || event.getDeltaDeaths() <= 0) { continue; }
            double at = event.getFirstSeen();
            if (windows.stream().anyMatch(row -> row.gameScore > 0 && row.start <= at && at < row.end)) { continue; }
            addGameWindow(windows, Collections.singletonList(event), peaks, start, end);
        }
        return windows;
    }

    /** 常规交手与补选的单独阵亡共用窗口和延伸规则，后者只接受阵亡后的强反应。 */
    private static void addGameWindow(List<Window> windows, List<Event> recent, List<Peak> peaks, double start, double end) {
        Event current = recent.get(recent.size() - 1);
        double a = recent.get(0).getFirstSeen(), b = current.getFirstSeen();
        boolean deathOnly = !current.isChange();
        double reactionStart = deathOnly ? b : a - 5;
        Peak peak = peaks.stream().filter(row -> row.getSecond() >= reactionStart && row.getSecond() <= b + 25)
                .max(Comparator.comparingInt(Peak::getScore)).orElse(null);
        int chat = peak == null ? 0 : peak.getScore();
        if (deathOnly && chat < DanmakuCandidateRecall.STRONG_REACTION) { return; }
        int game = deathOnly ? OUTCOME_POINTS : gameScore(recent);
        if (game == 0 || game + chat < MIN_SCORE) { return; }
        double from = Math.max(start, a - LEAD_SECONDS);
        double to = b + GAME_TAIL_SECONDS;
        if (chat >= REACTION_SCORE) {
            double initialEnd = Math.max(to, peak.getSecond() + REACTION_TAIL_SECONDS);
            to = peaks.stream().filter(later -> later.getScore() >= DanmakuCandidateRecall.STRONG_REACTION
                            && later.getSecond() > initialEnd && later.getSecond() <= initialEnd + 40
                            && later.getSecond() + REACTION_TAIL_SECONDS <= from + MAX_WINDOW_SECONDS)
                    .mapToDouble(later -> later.getSecond() + REACTION_TAIL_SECONDS).findFirst().orElse(initialEnd);
        }
        Window window = new Window(from, Math.min(end, to), game + chat, current.getKind());
        window.anchor = b;
        window.segmentStart = start;
        window.gameScore = game;
        for (Event event : recent) { window.events.add(event.getFirstSeen()); }
        if (chat >= REACTION_SCORE) { window.reactions.add(Math.min(end, peak.getSecond())); }
        windows.add(window);
    }

    /** 战果和弱提示只取较强一项，辅助、压力、结果在同窗各计一次。 */
    static int gameScore(List<Event> changes) {
        int kills = 0, weak = 0;
        double firstWeak = Double.NaN;
        boolean assist = false, escape = false, outcome = false;
        int pressure = 0, bonus = 0, penalty = 0;
        for (Event event : changes) {
            kills += event.getTargets();
            if (event.isWeak()) {
                if (Double.isNaN(firstWeak)) { firstWeak = event.getFirstSeen(); }
                weak = event.getFirstSeen() - firstWeak >= 4 ? 24 : 14;
            }
            assist |= event.isEligibleSelf() && event.getDeltaAssists() != null && event.getDeltaAssists() > 0;
            if (event.isPressure()) { pressure = Math.max(pressure, 12); }
            Combat fight = event.getCombat();
            if (fight != null && fight.isEscape()) {
                escape = true;
                continue;
            }
            outcome |= event.isOutcome();
            if (fight != null) {
                pressure = Math.max(pressure, fight.getPressurePoints());
                bonus = Math.max(bonus, fight.getAdjustment());
                penalty = Math.min(penalty, fight.getAdjustment());
            }
        }
        int base = Math.max(KILL_POINTS[Math.min(kills, 4)], weak);
        int adjustment = kills == 1 && bonus == 0 ? penalty : bonus;
        int score = base + (assist ? 6 : 0) + pressure + (outcome ? OUTCOME_POINTS : 0) + adjustment;
        return Math.min(60, Math.max(escape ? MIN_SCORE : 0, score));
    }

    /** 先算合并后的净成本，超出任一限制则整条放弃，不改变已经入选的素材。 */
    static List<Window> mergeAndLimit(List<Window> proposals) {
        List<Window> ordered = new ArrayList<>(proposals);
        Comparator<Window> ranking = Comparator.comparing((Window row) -> row.gameScore == 0)
                .thenComparing(Comparator.comparingDouble(Window::getScore).reversed())
                .thenComparing(Comparator.comparingInt(Window::getGameScore).reversed())
                .thenComparingDouble(row -> row.end - row.start).thenComparingDouble(Window::getAnchor);
        ordered.sort(ranking);
        List<Window> selected = new ArrayList<>();
        double seconds = 0;
        double chatSeconds = 0;
        for (Window proposal : ordered) {
            List<Window> overlaps = selected.stream().filter(row -> row.segmentStart == proposal.segmentStart
                    && row.start <= proposal.end && row.end >= proposal.start).collect(Collectors.toList());
            double start = proposal.start, end = proposal.end, covered = 0;
            for (Window old : overlaps) {
                start = Math.min(start, old.start);
                end = Math.max(end, old.end);
                covered += old.end - old.start;
            }
            double cost = end - start - covered;
            // 游戏窗口先选。随后纯弹幕只为新增的画面消耗兜底额度。
            double chatCost = proposal.gameScore == 0 ? cost : 0;
            if (end - start > MAX_WINDOW_SECONDS + 1e-6 || seconds + cost > CANDIDATE_BUDGET_SECONDS + 1e-6
                    || chatSeconds + chatCost > CHAT_ONLY_SECONDS + 1e-6) { continue; }
            chatSeconds += chatCost;
            Window best = overlaps.stream().min(ranking).orElse(proposal);
            Window merged = new Window(start, end, best.score, best.reason);
            merged.segmentStart = best.segmentStart;
            merged.anchor = best.anchor;
            merged.gameScore = best.gameScore;
            selected.removeAll(overlaps);
            overlaps.add(proposal);
            for (Window row : overlaps) {
                merged.events.addAll(row.events);
                merged.reactions.addAll(row.reactions);
            }
            seconds += cost;
            selected.add(merged);
        }
        selected.sort(Comparator.comparingDouble(Window::getStart));
        return selected;
    }

    /** 整场时间轴窗口，不绑定不存在的 Mac 路径。 */
    @Getter
    public static final class Window {
        private final double start;
        private final double end;
        private final double score;
        private final String reason;
        private int gameScore;
        private double anchor;
        private double segmentStart;
        private final SortedSet<Double> events = new TreeSet<>();
        private final SortedSet<Double> reactions = new TreeSet<>();
        public Window(double start, double end, double score, String reason) {
            if (!Double.isFinite(start) || !Double.isFinite(end) || start < 0 || end <= start) {
                throw new IllegalArgumentException("Invalid candidate interval");
            }
            this.anchor = start;
            this.start = start;
            this.end = end;
            this.score = score;
            this.reason = reason;
        }
    }
}
