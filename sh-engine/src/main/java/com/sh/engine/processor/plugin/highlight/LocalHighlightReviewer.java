package com.sh.engine.processor.plugin.highlight;

import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.GameFrameDetection;
import com.sh.engine.service.OcrService;
import com.sh.engine.model.highlight.VideoInterval;
import com.alibaba.fastjson.JSON;

import com.alibaba.fastjson.JSONObject;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.service.AsrService;
import com.sh.engine.task.highlight.HighlightJob.Candidate;

import dev.langchain4j.data.message.*;

import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

import javax.annotation.Resource;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;
import com.sh.engine.model.highlight.core.HighlightClipReview.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import static com.sh.engine.processor.plugin.highlight.HighlightModelClient.saveAudit;
import static com.sh.engine.processor.plugin.highlight.HighlightModelClient.saveFailureAudit;
import static com.sh.engine.processor.plugin.highlight.HighlightModelClient.imageInputs;

/** 已下载局部视频的多模态审片、证据校验及审计；不负责远端下载。 */
@Component
@Slf4j
public class LocalHighlightReviewer {
    private static final String PROMPT_VERSION = "candidate-event-evidence-v24";
    private static final double PTS_COMPARISON_EPSILON = .000001;
    private static final int ACTION_IMAGES = 12;
    private static final int OVERVIEW_IMAGES = 6;
    private static final int DETAIL_IMAGES = 6;
    private static final int DIALOGUE_IMAGES = 4;
    private static final int REACTION_LEAD_SECONDS = 4;
    private static final int OUTCOME_SECONDS = 20;
    private static final String JOINT_REVIEW =
            "本轮分别检查战斗和喜剧。两者可独立成立，不拿击杀代替笑点，也不要因缺少战果忽略具体反差。"
            + "先给最强判定。只有两类都成立时，在同一JSON另加other字段，放另一类完整的outcome=highlight判定，禁止嵌套。"
            + "纯对白问答由独立文字审核处理，这里判断需要画面才能成立的看点。";
    private static final int DENSE_INTERVAL_SECONDS = 1;
    private static final double DETAIL_INTERVAL_SECONDS = .25;
    private static final double DETAIL_MARGIN_SECONDS = 1.5;
    private static final int MAX_CHAT_REACTIONS = 24;
    private static final String REVIEW =
            "从观众角度审核游戏片段：可以是精彩操作，也可以是有完整铺垫和结局的搞笑反转。图片带真实PTS。"
                + "ASR可能误识别且不区分主播、队友和游戏语音；不能据此确定说话人、语气或笑声。弹幕只证明观众反应，不证明战果。"
                + "优先核实起因、关键变化、结局是否为同一动作。revive_chain已合并同屏本人战报，复活前后同一对手被击杀两次，不能另加击杀，"
                + "敌方存活人数和击杀次数不可互换。eliminationReason仅代表结算死因，不能推断意图。核对最后一次出现血条前后的操作及受击画面；跳帧、黑屏或死因不明不能当作反转。"
                + "有原声与结算反差时用原句编号定位，保留能揭示实际结果的画面；观众延迟反馈不决定结束帧。"
                + "先核对结构化本人HUD事实和图像过程，再判断稀缺性。lifeObservations中的死亡计时优先于残留正血量；"
                + "不得把队友、死亡后的击杀提示当成本人复活。计分板、商店、等待、普通击杀和普通一换一不自动算精彩。"
                + "不猜英雄、技能名或地图建筑层级，不用高地、极限等形容词补足未看见的操作。"
                + "MULTI_KILL需要本人多个击杀；LOW_HEALTH_OUTPLAY需要本人HUD支持交手时残血且存活；"
                + "OBJECTIVE_PLAY需要本人参与和可验证的目标变化，区分队友拆除与本人执行。MECHANICAL_OUTPLAY需要图像可见的具体技能规避、连招或走位价值，而非仅出现击杀播报。"
                + "COMIC_MOMENT需要具体可解释的预期与结果反差，或对白铺垫和画面结局形成笑点；普通失误、重复口头禅、弹幕哈哈哈本身都不成立。"
                + "不确定返回insufficient_evidence，普通片段返回not_highlight，不凑数量。"
                + "只返回JSON：{outcome:highlight/not_highlight/insufficient_evidence,score:0到10,"
                + "actor:self/teammate/spectated/unknown,kind:MULTI_KILL/LOW_HEALTH_OUTPLAY/MECHANICAL_OUTPLAY/OBJECTIVE_PLAY/COMIC_MOMENT/ORDINARY/UNCERTAIN,"
                + "evidenceIds:[至少两个图片编号，禁止语音编号],startEvidenceId:实际交手起点编号,coreEvidenceId:主导操作编号,"
                + "endEvidenceId:完整结局编号,lifeStates:[{evidenceId:编号,state:alive/dead/unknown}],reason:简短依据}。"
                + "保留必须有明确主体。"
                + HighlightModelClient.GRADE_INSTRUCTIONS + "lifeStates必须包含coreEvidenceId和endEvidenceId，未知可明确unknown。"
                + "startEvidenceId到endEvidenceId要覆盖操作因果及本组死亡结局；搞笑片段须包含让观众听懂或看懂的铺垫和笑点结局，不只截反应；不含无关走路和购物。"
                + "本人翻车后的对白或观战反应可以构成笑点，但输出必须从排除视角之前的本人铺垫开始，不能只截观战或事后聊天；不能把后续他人战果算给本人。"
                + "顶层evidenceIds、全部时间锚点和lifeStates只引用图片编号；语音编号只放action.speechEvidenceIds及对应comicBasis，不能混入图片字段。不要返回start或end时间。前后各12秒是观察窗口，剪点只保留必要的前因和结果。"
                + "outcome=highlight必须另含action:{type:CHAIN_KILLS/TURN_AND_KILL/SKILL_DODGE/POSITIONING/VISUAL_REVERSAL/DIALOGUE_PAYOFF,"
                + "description:具体可见操作，最多" + Action.MAX_DESCRIPTION_LENGTH + "个字符,evidenceIds:[至少3个过程图片编号，包含核心帧及其前后的过程]}。"
                + "COMIC_MOMENT只用VISUAL_REVERSAL或DIALOGUE_PAYOFF，description说明铺垫、反差与结局。"
                + "对白参与笑点时用DIALOGUE_PAYOFF，另含speechEvidenceIds:[speechEvidence中的原始转写编号]，引用语句必须完整保留在输出中；不要复写台词或猜说话人。"
                + "COMIC_MOMENT的action还必须有comicBasis:{relation:SPEECH_THEN_EVENT/EVENT_THEN_REACTION/DIALOGUE_EXCHANGE/VISUAL_INCONGRUITY,setupId:铺垫编号,payoffId:兑现编号}。"
                + "SPEECH_THEN_EVENT引用先发生的完整语句和后发生的图片；EVENT_THEN_REACTION引用先发生的图片和后发生的完整语句；"
                + "DIALOGUE_EXCHANGE引用先后两句原始转写；VISUAL_INCONGRUITY引用先后两张图片。图片须在action.evidenceIds，语句须在speechEvidenceIds。"
                + "严格按原文完整语义和输入时间核对因果：事后解释、假设或纠正不是事前宣言；不能删掉否定或转折来制造冲突。"
                + "描述中的心理、语气、自信或自嘲不能从转写推断。仅有打人后被打、结算失败或抱怨不构成喜剧；必须指出这些普通过程之外具体的荒诞或对白冲突。"
                + "observedSelfKills为0时，禁止选择CHAIN_KILLS和TURN_AND_KILL。actor为unknown的战报不证明本人击杀。"
                + "独立检查这组画面是否有对白与结果的反差，也可以保留确实可见的走位或技能规避。"
                + "combo_notice不自动归属本人；确认同一主体连杀时才返回comboEvidenceId:横幅附近图片编号，否则省略该字段。";
    @Resource private FfmpegFrameExtractor frameExtractor;
    @Resource private OcrService ocr;
    @Resource private HighlightModelClient model;
    @Resource private HighlightReviewCheckpoint checkpoint;
    @Resource private AsrService asr;
    @Resource private HighlightEditPlanner editPlanner;

    /** 将已接管视频及其对应弹幕绑定到候选自身的媒体时间轴。 */
    public static InputMapping input(File video, Candidate candidate, List<ChatLine> chat, String jobId) throws IOException {
        InputMapping mapping = new InputMapping();
        mapping.setFile(video.getCanonicalPath());
        mapping.setEventSeconds(candidate.getEventSeconds());
        mapping.setReactionSeconds(candidate.getReactionSeconds());
        mapping.setBytes(video.length());
        mapping.setModified(video.lastModified());
        mapping.setChat(chat.stream().filter(line -> candidate.getCandidateId().equals(line.getCandidateId()))
                .collect(Collectors.toList()));
        mapping.setDuration(candidate.getDuration());
        mapping.setSha256(candidate.getVideo().getSha256());
        if (candidate.getTimelineStart() != null) {
            mapping.setTimelineOrigin(new TimelineOrigin(jobId, candidate.getTimelineStart()));
        }
        return mapping;
    }

    /** 审完单个候选的全部动作；最终数量与时长只在整批比较之后限制。 */
    public List<HighlightClipReview> review(InputMapping mapping, File work, RemoteHighlightRules rules, HighlightContentContext context) throws Exception {
        File video = new File(mapping.getFile());
        validateMapping(mapping, video);
        File directory = new File(work, "review/" + video.getName().replace(".mp4", ""));
        // 接管后的输入已逐文件核验。事件、弹幕反应和时长均影响抽帧，必须一起参与恢复判断。
        String rootIdentity = checkpoint.identity(JSON.toJSONString(mapping), context,
                PROMPT_VERSION + rules.instructions() + DialogueReviewProtocol.VERSION, model.settingsIdentity());
        Optional<List<HighlightClipReview>> cached = checkpoint.load(video, directory, rootIdentity);
        if (cached.isPresent()) { return cached.get(); }
        List<HighlightClipReview> reviews = reviewCandidate(mapping, directory, new ReviewSession(video, rules, context, rootIdentity));
        checkpoint.save(directory, rootIdentity, reviews);
        return reviews;
    }

    /** 先过质量门槛，优先选有交叉证据的主看点；同类按审片分和必要时长排序。 */
    public List<HighlightClipReview> select(List<HighlightClipReview> reviewed, File work, HighlightReviewPolicy policy,
                                            HighlightContentContext context) throws IOException {
        List<HighlightClipReview> ranked = reviewed.stream().filter(HighlightClipReview::isAccepted)
                .filter(row -> row.getDecision().getScore() >= policy.getMinScore())
                .sorted(HighlightClipReview.PRIORITY)
                .collect(Collectors.toList());
        List<HighlightClipReview> selected = new ArrayList<>();
        double used = 0;
        for (HighlightClipReview row : ranked) {
            if (selected.size() >= policy.getMaxClips()) { break; }
            if (omitsVerifiedReversal(row, ranked)) { continue; }
            HighlightClipReview clip = editPlanner.refine(row, work, context);
            if (!clip.fits(policy) || used + clip.getOutputDuration() > policy.getMaxTotalSeconds()
                    || selected.stream().anyMatch(clip::overlaps)) { continue; }
            selected.add(clip);
            used += clip.getOutputDuration();
        }
        return selected;
    }

    /** 两路审片提名同一组原话时，不能因跳剪版更短而省掉已核实的战果。 */
    private static boolean omitsVerifiedReversal(HighlightClipReview clip, List<HighlightClipReview> ranked) {
        if (!clip.isDialogueDriven() || clip.getOutputIntervals().size() < 2) { return false; }
        ComicBasis basis = clip.getDecision().getAction().getComicBasis();
        for (HighlightClipReview other : ranked) {
            if (!other.isDialogueDriven() || !clip.getSource().equals(other.getSource())) { continue; }
            ComicBasis verified = other.getDecision().getAction().getComicBasis();
            if (verified.getGameFrameId() != null && verified.getSetupId().equals(basis.getSetupId())
                    && verified.getPayoffId().equals(basis.getPayoffId())) { return true; }
        }
        return false;
    }

    private List<HighlightClipReview> reviewCandidate(
            InputMapping mapping, File directory, ReviewSession session)
            throws Exception {
        File video = new File(mapping.getFile());
        double duration = mapping.getDuration();
        List<Frame> samples = scan(video, duration, directory, session.context.getGame());
        if (samples.isEmpty()) { throw new IOException("No frames available for candidate review"); }
        HighlightEvidence evidence = session.rules.interpret(samples);
        evidence.attachMedia(duration, video.getName(), asr.transcribeSegment(video, 0, (int) Math.floor(duration)), mapping.getChat());
        HighlightFocus.observeReactions(evidence);
        evidence = evidence.withTimeline(mapping.getTimelineOrigin());
        List<HighlightClipReview> reviews = new ArrayList<>();
        List<SpeechEvidence> speech = new ArrayList<>();
        List<HighlightClipReview> dialogues = reviewDialogues(session, evidence, speech, directory, samples);
        List<HighlightEvidence> windows = includeSettlements(evidence, evidence.reviewWindows(), speech);
        List<Double> cues = new ArrayList<>();
        for (SpeechEvidence line : speech) {
            cues.add((double) line.getStart());
            cues.add(Math.min(evidence.getDuration(), line.getEnd() + OUTCOME_SECONDS));
        }
        cues.addAll(mapping.getEventSeconds());
        for (double peak : mapping.getReactionSeconds()) {
            cues.add(Math.max(0, peak - REACTION_LEAD_SECONDS));
            cues.add(peak);
        }
        for (SpeechEvidence line : evidence.echoedSpeech()) { cues.add((double) line.getStart()); }
        for (int index = 0; index < windows.size(); index++) {
            HighlightEvidence window = windows.get(index);
            File action = new File(directory, String.format(Locale.ROOT, "action-%03d", index + 1));
            List<Frame> local = samples.stream().filter(frame -> frame.getPts() >= window.getContextStart()
                    && frame.getPts() <= window.getContextEnd()).collect(Collectors.toList());
            if (local.isEmpty()) { continue; }
            List<Frame> overview = reviewImages(local, window, cues, speech);
            reviews.addAll(reviewAction(session, window, local, action, overview));
        }
        reviews.addAll(dialogues);
        return reviews;
    }

    /** 战斗已结束后出现的对白和结算单独审，避免把后续死亡剪进上一场交火。 */
    private static List<HighlightEvidence> includeSettlements(HighlightEvidence evidence,
                                                              List<HighlightEvidence> windows, List<SpeechEvidence> speech) {
        if (windows.isEmpty() || speech.isEmpty()) { return windows; }
        List<HighlightEvidence> result = new ArrayList<>(windows);
        for (Event event : evidence.getEvents()) {
            if (!"session_result".equals(event.getKind())) { continue; }
            double end = event.getFirstSeen();
            HighlightEvidence window = evidence.forAction(Collections.singletonList(event), 2 * OUTCOME_SECONDS, 1);
            double action = lastHealthTime(window, end);
            for (SpeechEvidence line : speech) {
                if (!settlementCue(window, line, action, end)) { continue; }
                if (windows.stream().noneMatch(existing -> existing.getEvents().contains(event)
                        && existing.getContextStart() <= line.getStart() && existing.getContextEnd() >= line.getEnd())) {
                    result.add(window);
                    break;
                }
            }
        }
        return result;
    }

    /** 结算页往往晚于实际操作，优先按近期最后一次正血量取帧和匹配对白。 */
    private static double lastHealthTime(HighlightEvidence window, double end) {
        return window.getLifeObservations().stream().filter(row -> row.getHealth() != null && row.getHealth() > 0)
                .mapToDouble(LifeObservation::getPts).filter(time -> time <= end && end - time <= OUTCOME_SECONDS)
                .max().orElse(end);
    }

    /** 结算前已开始、能完整保留且与操作相邻的原句才可作为取图线索。 */
    private static boolean settlementCue(HighlightEvidence window, SpeechEvidence line, double action, double end) {
        return line.getStart() >= window.getContextStart() && line.getStart() <= end
                && line.getEnd() <= window.getContextEnd() && action - line.getEnd() <= OUTCOME_SECONDS;
    }

    /** 先读原句与弹幕。纯对白独立核对，待画面兑现的原句同时为综合审核提供时间线索。 */
    private List<HighlightClipReview> reviewDialogues(ReviewSession session, HighlightEvidence evidence, List<SpeechEvidence> speech,
                                                     File directory, List<Frame> samples) throws IOException {
        DialogueReviewProtocol input = new DialogueReviewProtocol(evidence, session.context);
        if (input.getSpeechIndex().isEmpty()) { return Collections.emptyList(); }
        File group = new File(directory, "dialogues");
        saveAudit(new File(group, "speech-index.json"), input.getSpeechIndex());
        JSONObject response = model.request(Collections.singletonList(TextContent.from(input.overviewPrompt())),
                Collections.emptyMap(), group, "dialogue_overview", DialogueReviewProtocol.VERSION);
        List<Decision> proposals;
        try {
            proposals = input.decodeProposals(response);
            speech.addAll(input.visualCues(response));
        } catch (IOException invalid) {
            saveFailureAudit(group, "invalid_dialogue", invalid);
            throw invalid;
        }
        List<HighlightClipReview> result = new ArrayList<>();
        for (int index = 0; index < proposals.size(); index++) {
            Decision proposal = proposals.get(index);
            if (!proposal.isHighlight()) { continue; }
            File action = new File(directory, String.format(Locale.ROOT, "dialogue-%03d", index + 1));
            HighlightClipReview first = new HighlightClipReview(session.video, proposal, evidence, Collections.emptyMap(), action.getName());
            if (first.getOutputDuration() <= 0) { continue; }
            String identity = session.identity + JSON.toJSONString(proposal);
            Optional<List<HighlightClipReview>> previous = checkpoint.load(session.video, action, identity);
            if (previous.isPresent()) {
                result.addAll(previous.get());
            } else {
                HighlightClipReview review = refineAction(session, first, samples, action);
                checkpoint.save(action, identity, Collections.singletonList(review));
                result.add(review);
            }
        }
        saveAudit(new File(group, "validation.json"), result);
        return result;
    }

    /** 同一组图片只问一次。已确认战果和完整反差直接进入比较，动作细节与存疑边界才补帧。 */
    private List<HighlightClipReview> reviewAction(ReviewSession session, HighlightEvidence evidence, List<Frame> samples,
                                                   File directory, List<Frame> overview) throws IOException {
        String identity = session.identity + JSON.toJSONString(evidence.getEvents())
                + JSON.toJSONString(overview.stream().map(Frame::getPts).collect(Collectors.toList()));
        Optional<List<HighlightClipReview>> previous = checkpoint.load(session.video, directory, identity);
        if (previous.isPresent()) { return previous.get(); }
        List<HighlightClipReview> result = new ArrayList<>();
        for (HighlightClipReview first : decide(session, evidence, overview, directory, null)) {
            Decision decision = first.getDecision();
            boolean uncertain = Arrays.asList("unverified_low_health_survival", "life_state_conflict",
                    "incomplete_action_sequence").contains(first.getValidationIssue());
            if (decision.isHighlight() && first.getOutputDuration() > 0 && uncertain) {
                File action = new File(directory.getParentFile(), first.getActionDirectory());
                result.add(refineAction(session, first, samples, action));
            } else {
                result.add(first);
            }
        }
        checkpoint.save(directory, identity, result);
        return result;
    }

    /** 复用已识别的锚点，新增亚秒画面才做 OCR。对白只保留必要的场景背景。 */
    private HighlightClipReview refineAction(ReviewSession session, HighlightClipReview first, List<Frame> samples,
                                               File directory) throws IOException {
        HighlightEvidence evidence = first.getEvidence();
        List<Frame> detail = detailSamples(session.video, first, samples, new File(directory, "detail-frames"));
        if (first.isDialogueDriven()) {
            evidence = evidence.forRange(first.getStart(), first.getEnd());
        } else {
            Map<Double, Frame> combined = new TreeMap<>();
            for (Frame frame : samples) { combined.put(frame.getPts(), frame); }
            for (Frame frame : detail) {
                if (!combined.containsKey(frame.getPts())) {
                    combined.put(frame.getPts(), recognizeFrame(frame.getPts(), new File(frame.getImage()), session.context.getGame()));
                }
            }
            evidence = evidence.withLifeObservations(session.rules.interpret(new ArrayList<>(combined.values())).getLifeObservations());
            saveAudit(new File(directory, "detail/ocr.json"), detail.stream().map(frame -> combined.get(frame.getPts())).collect(Collectors.toList()));
        }
        return decide(session, evidence, detail, new File(directory, "detail"), first).get(0);
    }

    /** 初审可同时返回两种看点，细看只能复核当前动作。所有结论复用原有证据约束。 */
    private List<HighlightClipReview> decide(ReviewSession session, HighlightEvidence evidence, List<Frame> supplied,
                                              File directory, HighlightClipReview first) throws IOException {
        List<Content> blocks = new ArrayList<>();
        DialogueReviewProtocol dialogue = first != null && first.isDialogueDriven()
                ? new DialogueReviewProtocol(evidence, session.context) : null;
        String instruction = first == null ? JOINT_REVIEW : "只复核当前看点，类型为" + first.getDecision().getKind() + "，只给一条判定。";
        Map<String, ImageEvidence> imageIndex = imageInputs(supplied, blocks, "");
        String prompt = dialogue == null ? REVIEW + instruction + session.rules.instructions()
                + "\n任务主体：" + JSON.toJSONString(session.context) + "\n结构化证据：" + JSON.toJSONString(new ReviewFacts(evidence))
                : dialogue.detailPrompt(imageIndex);
        blocks.add(0, TextContent.from(prompt));
        if (dialogue != null) { saveAudit(new File(directory, "speech-index.json"), dialogue.getSpeechIndex()); }
        JSONObject reply = model.request(blocks, imageIndex, directory, "review", dialogue == null ? PROMPT_VERSION : DialogueReviewProtocol.VERSION);
        try {
            Decision decision = dialogue == null ? decodeDecision(reply) : dialogue.decodeDetail(reply);
            String action = first == null ? directory.getName() : first.getActionDirectory();
            List<HighlightClipReview> reviews = new ArrayList<>();
            reviews.add(new HighlightClipReview(session.video, decision, evidence, imageIndex, action));
            if (reply.get("other") != null) {
                if (first != null || !decision.isHighlight() || !(reply.get("other") instanceof JSONObject)) {
                    throw new IOException("Unexpected secondary highlight");
                }
                JSONObject row = reply.getJSONObject("other");
                Decision other = decodeDecision(row);
                if (!other.isHighlight() || row.get("other") != null
                        || (decision.getKind() == Kind.COMIC_MOMENT) == (other.getKind() == Kind.COMIC_MOMENT)) {
                    throw new IOException("Secondary highlight must cover the other perspective");
                }
                reviews.add(new HighlightClipReview(session.video, other, evidence, imageIndex, action + "-other"));
            }
            saveAudit(new File(directory, "validation.json"), reviews);
            return reviews;
        } catch (IOException invalid) {
            saveFailureAudit(directory, "invalid_evidence", invalid);
            throw invalid;
        }
    }

    /** 在争议画面前后各 1.5 秒补帧，保留已核实的关键画面。 */
    private List<Frame> detailSamples(File video, HighlightClipReview review, List<Frame> overview, File directory)
            throws IOException {
        if (review.isDialogueDriven()) { return dialogueSamples(video, review, directory, overview); }
        Map<Double, Frame> frames = new TreeMap<>();
        for (ImageEvidence anchor : review.keyImages()) {
            double from = Math.max(review.getEvidence().getContextStart(), anchor.getPts() - DETAIL_MARGIN_SECONDS);
            double to = Math.min(review.getEvidence().getContextEnd(), anchor.getPts() + DETAIL_MARGIN_SECONDS);
            for (FfmpegFrameExtractor.EvidenceFrame image : frameExtractor.evidence(video, from, to,
                    DETAIL_INTERVAL_SECONDS, new File(directory, "at-" + Math.round(anchor.getPts() * 1000)))) {
                if (image.getPts() >= from && image.getPts() <= to) {
                    frames.put(image.getPts(), new Frame(image.getPts(), image.getImage().getCanonicalPath(), null));
                }
            }
        }
        Map<Double, Frame> selected = new TreeMap<>();
        for (ImageEvidence anchor : review.keyImages()) {
            selected.put(anchor.getPts(), new Frame(anchor.getPts(), anchor.getImage(), null));
        }
        for (Frame frame : overview) {
            boolean result = review.getEvidence().getEvents().stream().anyMatch(event -> "self".equals(event.getActor())
                    && Math.abs(event.getFirstSeen() - frame.getPts()) <= PTS_COMPARISON_EPSILON);
            if (result && selected.size() < DETAIL_IMAGES) { selected.putIfAbsent(frame.getPts(), frame); }
        }
        List<Frame> dense = new ArrayList<>(frames.values());
        int slots = DETAIL_IMAGES - selected.size();
        for (int slot = 0; slot < slots && !dense.isEmpty(); slot++) {
            Frame frame = dense.get((int) Math.round((dense.size() - 1) * slot / Math.max(1d, slots - 1)));
            selected.putIfAbsent(frame.getPts(), frame);
        }
        for (Frame frame : dense) {
            if (selected.size() < DETAIL_IMAGES) { selected.putIfAbsent(frame.getPts(), frame); }
        }
        return new ArrayList<>(selected.values());
    }

    /** 先取对白原句的场景图，复用原有逐秒画面核对中间的本人战果。 */
    private List<Frame> dialogueSamples(File video, HighlightClipReview review, File directory,
                                        List<Frame> overview) throws IOException {
        List<Frame> selected = new ArrayList<>();
        for (VideoInterval interval : review.getOutputIntervals()) {
            double from = interval.getSecondFromVideoStart();
            double to = interval.getSecondToVideoEnd();
            List<FfmpegFrameExtractor.EvidenceFrame> images = frameExtractor.evidence(video, from, to,
                    to - from, new File(directory, "speech-" + Math.round(from * 1000)));
            for (FfmpegFrameExtractor.EvidenceFrame image : images) {
                if (image.getPts() < from || image.getPts() >= to) { continue; }
                selected.add(new Frame(image.getPts(), image.getImage().getCanonicalPath(), null));
                break;
            }
            if (selected.size() == DIALOGUE_IMAGES) { break; }
        }
        HighlightEvidence evidence = review.getEvidence();
        for (Frame frame : overview) {
            if (selected.size() >= DETAIL_IMAGES) { break; }
            if (frame.getPts() < review.getStart() || frame.getPts() >= review.getEnd()) { continue; }
            if (evidence.dialogueResultAt(frame.getPts())
                    && selected.stream().noneMatch(row -> row.getPts() == frame.getPts())) { selected.add(frame); }
        }
        selected.sort(Comparator.comparingDouble(Frame::getPts));
        return selected;
    }

    /** 结算有延迟，先保留血条消失前后的操作和完整铺垫，避免此前战报耗尽取图名额。 */
    private static List<Double> settlementMoments(HighlightEvidence evidence, List<SpeechEvidence> speech) {
        List<Double> moments = new ArrayList<>();
        for (Event event : evidence.getEvents()) {
            if (!"session_result".equals(event.getKind())) { continue; }
            double end = event.getFirstSeen();
            moments.add(end);
            double action = lastHealthTime(evidence, end);
            if (action < end) {
                moments.add(action - 1);
                moments.add(action);
                moments.add(action + 1);
            }
            for (SpeechEvidence line : speech) {
                if (settlementCue(evidence, line, action, end)) { moments.add((double) line.getStart()); }
            }
        }
        return moments;
    }

    /** 战果与结局优先，语音和弹幕只定位，剩余名额均匀补充场景。 */
    private static List<Frame> reviewImages(List<Frame> samples, HighlightEvidence evidence, List<Double> cues,
                                            List<SpeechEvidence> speech) {
        NavigableMap<Double, Frame> frames = new TreeMap<>();
        for (Frame frame : samples) { frames.put(frame.getPts(), frame); }
        Set<Frame> chosen = new LinkedHashSet<>();
        List<Double> moments = settlementMoments(evidence, speech);
        for (Event event : evidence.getEvents()) {
            if (event.isChange() || event.isEligibleSelf() || event.getComboSize() != null
                    || event.getDeltaDeaths() != null && event.getDeltaDeaths() > 0) {
                moments.add(event.getFirstSeen());
                if (event.isOutcome() || event.getComboSize() != null) { moments.add(event.getLastSeen()); }
            }
        }
        // 未知视角的提示也能定位过程，但不授予本人战果。
        if (moments.isEmpty() && !evidence.getEvents().isEmpty()) {
            DoubleSummaryStatistics times = evidence.getEvents().stream().mapToDouble(Event::getFirstSeen).summaryStatistics();
            moments.add(times.getMin());
            moments.add(times.getMax());
        }
        int limit = moments.isEmpty() && cues.isEmpty() ? OVERVIEW_IMAGES : ACTION_IMAGES;
        List<Double> targets = evidence.combatMoments();
        targets.addAll(moments);
        if (!moments.isEmpty()) {
            double first = Collections.min(moments);
            double last = Collections.max(moments);
            targets.add(first - 1);
            targets.add(last - 1);
            targets.add(last + 1);
            targets.add(first - REACTION_LEAD_SECONDS);
            targets.add(last + REACTION_LEAD_SECONDS);
        }
        evidence.getLifeObservations().stream()
                .filter(row -> !row.isDead() && row.getHealth() != null && row.getMaximumHealth() != null)
                .min(Comparator.comparingDouble(row -> row.getHealth() / (double) row.getMaximumHealth()))
                .ifPresent(row -> targets.add(row.getPts()));
        targets.addAll(cues);
        for (double at : targets) {
            if (at < evidence.getContextStart() || at > evidence.getContextEnd()) { continue; }
            Double left = frames.floorKey(at);
            Double right = frames.ceilingKey(at);
            chosen.add(frames.get(left == null || right != null && right - at < at - left ? right : left));
            if (chosen.size() == limit) { break; }
        }
        if (chosen.size() < limit) { chosen.add(samples.get(0)); }
        if (chosen.size() < limit) { chosen.add(samples.get(samples.size() - 1)); }
        while (chosen.size() < Math.min(limit, frames.size())) {
            Frame midpoint = null;
            double widest = -1;
            for (Frame candidate : samples) {
                if (chosen.contains(candidate)) { continue; }
                double nearest = chosen.stream().mapToDouble(frame -> Math.abs(frame.getPts() - candidate.getPts()))
                        .min().orElse(0);
                if (nearest > widest) { widest = nearest; midpoint = candidate; }
            }
            if (midpoint == null) { break; }
            chosen.add(midpoint);
        }
        return chosen.stream().sorted(Comparator.comparingDouble(Frame::getPts)).collect(Collectors.toList());
    }

    /** 精审保留每秒采样，关键时间点另做密集识别。 */
    private List<Frame> scan(File video, double duration, File directory, HighlightGame game) throws IOException {
        List<Frame> samples = new ArrayList<>();
        List<FfmpegFrameExtractor.EvidenceFrame> images =
                frameExtractor.evidence(video, 0, duration, DENSE_INTERVAL_SECONDS, directory);
        for (FfmpegFrameExtractor.EvidenceFrame frame : images) {
            samples.add(recognizeFrame(frame.getPts(), frame.getImage(), game));
        }
        saveAudit(new File(directory, "ocr.json"), samples);
        return samples;
    }

    /** 概览与细看复用同一 OCR 入口，亚秒画面不能套用邻近整秒帧的 HUD。 */
    private Frame recognizeFrame(double pts, File file, HighlightGame game) throws IOException {
        byte[] jpeg = Files.readAllBytes(file.toPath());
        GameFrameDetection detection = ocr.detectFrames(game, Collections.singletonList(jpeg)).get(0);
        return new Frame(pts, file.getCanonicalPath(), detection);
    }

    /** 候选路径、大小与修改时间必须与远端输入账本完全一致。 */
    private static void validateMapping(InputMapping mapping, File file) throws IOException {
        if (!file.isFile() || !file.getCanonicalPath().equals(mapping.getFile())
                || file.length() != mapping.getBytes()
                || file.lastModified() != mapping.getModified()) {
            throw new IOException("Candidate file identity does not match its source mapping");
        }
    }

    /** JSON仅留在外部响应边界，进入结果规则前完成原始字段类型检查。 */
    private static Decision decodeDecision(JSONObject reply) throws IOException {
        if (!(reply.get("score") instanceof Number)
                || !(reply.get("reason") instanceof String) || !(reply.get("actor") instanceof String)
                || !(reply.get("kind") instanceof String) || reply.containsKey("start") || reply.containsKey("end")) {
            throw new IOException("Invalid review schema or literal times");
        }
        if ("highlight".equals(HighlightModelClient.outcome(reply))) {
            if (!(reply.get("action") instanceof JSONObject)) { throw new IOException("Missing action protocol"); }
            JSONObject action = reply.getJSONObject("action");
            if (!(action.get("type") instanceof String) || !(action.get("description") instanceof String)
                    || !(action.get("evidenceIds") instanceof List)) { throw new IOException("Invalid action protocol"); }
            validateIdentifiers(action.get("evidenceIds"));
            if (action.get("speechEvidenceIds") != null) {
                validateIdentifiers(action.get("speechEvidenceIds"));
            }
            if (action.containsKey("comicBasis")) {
                if (!(action.get("comicBasis") instanceof JSONObject)) { throw new IOException("Invalid comic basis protocol"); }
                JSONObject basis = action.getJSONObject("comicBasis");
                if (!(basis.get("relation") instanceof String) || !(basis.get("setupId") instanceof String)
                        || !(basis.get("payoffId") instanceof String)) { throw new IOException("Invalid comic basis references"); }
            }
            if (reply.get("comboEvidenceId") != null && !(reply.get("comboEvidenceId") instanceof String)) {
                throw new IOException("Invalid combo evidence identifier");
            }
            if (!(reply.get("evidenceIds") instanceof List) || !(reply.get("lifeStates") instanceof List)
                    || !(reply.get("startEvidenceId") instanceof String) || !(reply.get("coreEvidenceId") instanceof String)
                    || !(reply.get("endEvidenceId") instanceof String)) { throw new IOException("Missing review anchors or checks"); }
            validateIdentifiers(reply.get("evidenceIds"));
            for (Object check : reply.getJSONArray("lifeStates")) {
                if (!(check instanceof JSONObject) || !(((JSONObject)check).get("evidenceId") instanceof String)
                        || !(((JSONObject)check).get("state") instanceof String)) { throw new IOException("Invalid life check type"); }
            }
        }
        HighlightModelClient.validateGrades(reply);
        try { return reply.toJavaObject(Decision.class); }
        catch (RuntimeException invalid) { throw new IOException("Invalid review response types", invalid); }
    }

    /** 图片与语音引用共用同一外部协议约束，不允许 JSON 把数字等隐式转为编号。 */
    private static void validateIdentifiers(Object value) throws IOException {
        if (!(value instanceof List)) { throw new IOException("Invalid evidence identifiers"); }
        for (Object id : (List<?>) value) {
            if (!(id instanceof String)) { throw new IOException("Invalid evidence identifier type"); }
        }
    }

    /** 模型输入仅保留一次转写和有界评论摘要；完整原始证据仍存于领域结果与检查点。 */
    @Getter
    private static final class ReviewFacts {
        private final List<Event> events;
        private final List<BlockedInterval> blockedIntervals;
        private final List<LifeObservation> lifeObservations;
        private final List<SpeechEvidence> speechEvidence;
        private final List<ChatReaction> chat;
        private final double contextStart;
        private final double contextEnd;
        private final int observedSelfKills;
        private final int observedSelfDeaths;

        private ReviewFacts(HighlightEvidence evidence) {
            events = evidence.getEvents();
            blockedIntervals = evidence.getBlockedIntervals();
            lifeObservations = evidence.getLifeObservations();
            contextStart = evidence.getContextStart();
            contextEnd = evidence.getContextEnd();
            speechEvidence = evidence.getSpeechEvidence();
            chat = evidence.chatReactions(MAX_CHAT_REACTIONS);
            observedSelfKills = evidence.getObservedSelfKills();
            observedSelfDeaths = evidence.getObservedSelfDeaths();
        }
    }

    @AllArgsConstructor
    private static final class ReviewSession {
        private final File video;
        private final RemoteHighlightRules rules;
        private final HighlightContentContext context;
        private final String identity;
    }
}
