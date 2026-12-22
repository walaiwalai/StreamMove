package com.sh.task.highlight;

import com.sh.task.model.HighlightContentContext;
import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightEvidence;
import com.sh.task.model.HighlightFocus;
import com.sh.task.model.OcrTextDetection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.sh.task.service.StreamDetectClient;
import com.sh.task.model.VideoInterval;
import com.alibaba.fastjson.*;
import com.alibaba.fastjson.annotation.JSONField;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.sh.common.utils.FileStoreUtil;
import com.sh.task.model.HighlightClipReview.*;
import dev.langchain4j.data.message.*;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import static com.sh.task.highlight.HighlightModelClient.*;

/** 同一份主体、操作与战果用于标题；游戏和主播由代码固定，文案模型只写正文。 */
@Component
@Slf4j
public class HighlightHeadlineWriter {
    private static final String VERSION = "audience-retained-evidence-v29";
    private static final int MAX_BODY_LENGTH = 24;
    // 成片和各发布平台共用一个标题，含前缀不超过最短平台上限。
    private static final int MAX_TITLE_LENGTH = 30;
    private static final int MAX_DRAFTS = 3;
    private static final int MAX_HEADLINE_IMAGES = 6;
    private static final int MAX_SCENE_IMAGES = 12;
    private static final int MAX_SCREEN_TEXTS = 24;
    private static final float MIN_SCREEN_CONFIDENCE = .85f;
    private static final double MIN_SCENE_INTERVAL_SECONDS = .2;
    private static final String SNAPSHOT_REJECTION = "抽帧不能证明精确耗时、结局血量、因果或对战人数，不写这些信息。";
    // “一血”也表示首杀，单独出现时不能当作剩余血量。
    private static final Pattern SNAPSHOT_QUANTITY = Pattern.compile(
            "[\\p{Nd}零〇一二两三四五六七八九十百半]\\s*(?:秒|[点滴]血)|"
            + "(?:[\\p{Nd}零〇二两三四五六七八九十百]|[剩余十]一)\\s*(?:血|HP)|一\\s*HP|"
            + "(?:血量|HP)\\s*(?:\\p{Nd}|(?:只剩|仅剩|剩下|剩|还有|为)\\s*[\\p{Nd}零〇一二两三四五六七八九十百]|[零〇一二两三四五六七八九十百]{2,})",
            Pattern.CASE_INSENSITIVE);
    private static final String DRAFT = "为给定片段写短视频标题正文。游戏和主播由程序添加，不重复前缀。"
            + "像观众把这段发给朋友一样说一句话。围绕给定coreEvidenceId对应的核心画面或对白兑现句，写出困境下的具体动作、人物互动，或观众预期与结局的反差。"
            + "如果有核实的连杀，把它和最出人意料的动作或处境放在一起。两句短话用标点分开，不在结局后面追加面板数据。"
            + "转写未区分说话人，不能写成某位参与者的指令或承诺。保留原话否定的对象和范围，不能把拒绝帮助改成禁止行动。"
            + "正文描述场面、操作或未指认说话人的互动；省略主语也不能把未知说话人的话写成主播宣言。"
            + "直接面向普通观众讲看点，像观众分享精彩操作时的自然说法，不解释证据来源或分析过程。verifiedActionCreator只确认已观察动作的本人归属，可以用姓名或代词；它不证明未展示的动作，也不等于知道语音说话人。作品水印不能推翻任务已核实的动作主体。"
            + "只描述有证据的片段内容；对白笑点可突出互动本身，不要把玩笑当作真实身份关系，不借现实生死或人格攻击吸引点击，不虚构英雄、技能、人数、血量、胜负或他人反应。"
            + "只在lifeObservations显示本人存活且血量不超过四分之一时写残血，不能用末尾状态描述进场。不写具体秒数和血量数值。"
            + "keyword仅是经过核对的可用术语，不要求原样出现，不强塞次数统计。kills和deaths仅为OCR观测增量，可能漏识别，不能当作整局总数或用来否认图片的真实结果。正文抓住一个让人好奇的具体看点，避免用随后、结算显示等步骤复述代替文案。"
            + "只用keyword中已核对的连杀称号。复活后可再次被击败，击杀次数不代表人数。拆包必须有defusing事件且明确操作者。"
            + "只按原始语句与实际图片判断看点，不补造先前承诺、说话人或反转；严格核对否定、转折和先后关系；不能从评论标点推断具体观众反应或因果。"
            + "events的firstSeen是首次观测，lastSeen是战报持续显示结束，不能当作期间一直发生新操作。target是动作对象而非操作者身份；队友、对手名字不能当作本人角色。screenTexts为对应图片的OCR，也可能误识别，结合图片核对界面动作含义。"
            + "语音中的请求、指令、打算不证明动作已经执行；描述同时发生或因果关系必须有对应时刻的画面支持。普通初始状态到普通胜负不是独特反差，优先写只有这段才成立的操作或互动。"
            + "问句只用于有悬念的目标，反差要有原话或前后画面。只见先后不能写因果。去掉姓名能套给大多数回合的文案重写。"
            + "正文最多24字符，单行、不用emoji。一次给出最多3条不同题眼的候选，不把同一个结果改成几句近义话。数量与其对应称号是同一个结果，不是两个看点；套一个怎么就、竟然等问句也不能替代具体打法、处境、互动或反差。前后同义重复同样淘汰。不为凑候选补造事实。没有可成立的具体看点时返回空数组。只返回JSON {candidates:[{title:正文,focusId:给定编号}]}。";
    private static final String CHECK = "独立审核所有完整发布标题的事实与自然吸引力，按观众最想点击的顺序排列通过者。"
            + "verifiedActionCreator非空时只确认已观察动作的本人归属，不证明未展示的动作；标题用该姓名或他描述已确认操作，不属于语音认领，不需要再从人脸或水印猜身份；为空时不能认领未知操作者。"
            + "语音未区分说话人。指定队友、主播等角色发言也算指认，speechAttribution必须为CREATOR_OR_IDENTIFIED_PERSON且grounded=false。没有指认才是NONE_OR_UNSPECIFIED。"
            + "创作者前缀标明作品归属，不替未知语音署名；不能把动作主语与说话人混为一谈。标题作者的修辞设问不是原片台词，但仍不能补造战果或他人反应。图片中的采集或转播水印不改变任务主体。"
            + "只依一手图片、界面OCR、实际保留语句和结构化事件，不虚构人物、技能、人数、血量、生死、台词或他人反应；不使用未提供的观众评论补事实。"
            + "核对动作主体、原话的否定范围和结局。不能把不同时刻的状态拼在一起。指令或进度条不证明本人执行，持续战报不证明新击杀。"
            + "再比较文案是否像普通观众会说的话，并分类正文实际写出的题眼：OPERATION_DETAIL是具体打法或特殊处境；INTERACTION是真实人物互动或分工；REVERSAL是有铺垫的预期落差；RESULT_RESTATEMENT只是数量、称号或胜负的重述；REDUNDANT_PHRASE是前后同义堆叠；NONE是没有具体看点。"
            + "题眼必须出现在正文，不能由审核者看图后另补一个标题没写出的亮点。数量与对应称号属于同一结果，不是双看点；加设问或惊讶词仍是结果重述。相同含义重复两遍不能因口语化而通过。说明正文哪段措辞表达了哪种具体看点及其一手依据；后三类engaging=false。事实修正不能退化为冷统计。"
            + "精彩操作可单独成立，不要求硬造笑点或悬念；没有依据的反应和夸张不能作为吸引力。证据不足或不自然的全部淘汰。"
            + "只返回JSON {assessments:[每条恰好一次，含titleId,grounded:boolean,engaging:boolean,hookType:上述分类,"
            + "speechAttribution:NONE_OR_UNSPECIFIED/CREATOR_OR_IDENTIFIED_PERSON,evidenceIds:[实际图片或语句编号],reason:依据],"
            + "rankedTitleIds:[通过标题编号，按吸引力排序，可以为空]}。grounded=true至少引用一个一手编号，不遗漏或混用编号。";
    @Resource private HighlightModelClient model;
    @Resource private FfmpegFrameExtractor frames;
    @Resource private StreamDetectClient streamDetectClient;

    /** 有效阶段结果可在编码重试时复用；事实、主体、提示词或模型配置变化会失效。 */
    public Headline write(HighlightContentContext context, List<HighlightClipReview> selected, File work) throws IOException {
        if (selected == null || selected.isEmpty() || selected.stream().anyMatch(clip -> clip == null || !clip.isAccepted())) {
            throw new IllegalArgumentException("Headline requires accepted evidence");
        }
        HighlightClipReview lead = selected.get(0);
        Facts facts = new Facts(context, lead);
        // 从审片检查点恢复时图片索引的遍历顺序可能改变，按编号生成稳定签名。
        String signature = DigestUtils.sha256Hex(VERSION + model.settingsIdentity() + FileStoreUtil.sha256(lead.getSource())
                + JSON.toJSONString(facts) + JSON.toJSONString(facts.echoedSpeechIds)
                + JSON.toJSONString(lead, SerializerFeature.MapSortField, SerializerFeature.DisableCircularReferenceDetect));
        File directory = new File(work, "headline"), saved = new File(directory, "checkpoint.json");
        saveAudit(new File(directory, "speech-index.json"), facts.speechIndex);
        if (saved.isFile()) {
            JSONObject value = JSON.parseObject(new String(Files.readAllBytes(saved.toPath()), StandardCharsets.UTF_8));
            Headline previous = new Headline(value.getString("title"), value.getObject("origin", Origin.class),
                    value.getString("focusId"), value.getString("signature"));
            if (previous.origin == Origin.GENERATED && previous.title != null
                    && DigestUtils.sha256Hex(signature + previous.title).equals(previous.signature)
                    && facts.focusId.equals(previous.focusId) && previous.title.startsWith(context.titlePrefix())
                    && previous.title.length() <= MAX_TITLE_LENGTH
                    && facts.rejections(previous.title.substring(context.titlePrefix().length())).isEmpty()) {
                saveAudit(new File(directory, "final.json"), previous);
                return previous;
            }
        }
        if (lead.isDialogueDriven()) {
            facts.images = Collections.emptyMap();
        } else {
            facts.images = sceneImages(lead, new File(directory, "scene"));
            facts.screenTexts = screenTexts(facts.images);
        }
        Headline result = model.isEnabled() ? refine(facts, directory, signature)
                : new Headline(null, Origin.MODEL_UNAVAILABLE, facts.focusId, signature);
        if (result.origin == Origin.GENERATED) { FileStoreUtil.saveAtomically(saved, result); }
        saveAudit(new File(directory, "final.json"), result);
        return result;
    }

    /** 合法审核否决后按原始证据修正一次；依赖或协议失败不重试，未通过文案不交付。 */
    private Headline refine(Facts facts, File directory, String signature) throws IOException {
        try {
            String feedback = "";
            for (int attempt = 0; attempt < 2; attempt++) {
                String suffix = attempt == 0 ? "" : "-revision";
                File draftDirectory = new File(directory, "draft" + suffix), checkDirectory = new File(directory, "check" + suffix);
                List<Content> draft = imageInputs(DRAFT + "本次正文最多" + facts.bodyLimit + "字。" + JSON.toJSONString(facts), facts.images);
                if (!facts.echoedSpeechIds.isEmpty()) {
                    draft.add(TextContent.from("弹幕复述过的片内语句编号，仅供选题参考：" + JSON.toJSONString(facts.echoedSpeechIds)));
                }
                if (!feedback.isEmpty()) { draft.add(TextContent.from(feedback)); }
                JSONObject reply = model.request(draft, facts.images,
                        draftDirectory, "headline_draft", VERSION);
                Set<String> rejected = new LinkedHashSet<>();
                List<Draft> candidates = decodeDrafts(reply, facts, rejected);
                saveAudit(new File(draftDirectory, "validation.json"), reply);
                if (candidates.isEmpty()) {
                    feedback = String.join("", rejected) + (rejected.contains(SNAPSHOT_REJECTION)
                            ? "这一轮不要写任何数字、数量、人数或连杀称号。仅在有本人残血证据的时刻用“残血”概括处境。用一句自然的观众口吻写清具体操作、处境和画面中的结果。"
                            : "换一个角度，写画面中可核实的具体动作或保留的原话。");
                    continue;
                }
                JSONObject check = model.request(imageInputs(CHECK + "待审完整发布标题=" + JSON.toJSONString(candidates)
                        + JSON.toJSONString(facts), facts.images),
                        facts.images, checkDirectory, "headline_check", VERSION);
                Optional<Draft> chosen = select(check, candidates, facts);
                saveAudit(new File(checkDirectory, "validation.json"), check);
                if (chosen.isPresent()) {
                    String title = chosen.get().fullTitle;
                    return new Headline(title, Origin.GENERATED, facts.focusId, DigestUtils.sha256Hex(signature + title));
                }
                feedback = revision(check, facts) + String.join("", rejected);
            }
            return new Headline(null, Origin.DRAFT_REJECTED, facts.focusId, signature);
        } catch (IOException | RuntimeException error) {
            saveFailureAudit(directory, "headline_refinement_failed", error);
            log.warn("Headline refinement failed, clipId: {}", facts.focusId, error);
            return new Headline(null, Origin.REFINEMENT_FAILED, facts.focusId, signature);
        }
    }

    /** 修订只传否决原因。旧排名和文案可能与最终的证据判定冲突，不得用来举证。 */
    private static String revision(JSONObject check, Facts facts) {
        StringBuilder feedback = new StringBuilder("上一轮全部未通过。以下审核意见不提供新事实。");
        boolean attributed = false;
        for (Object item : check.getJSONArray("assessments")) {
            JSONObject assessment = (JSONObject) item;
            feedback.append(assessment.getString("reason")).append("。");
            attributed |= SpeechAttribution.CREATOR_OR_IDENTIFIED_PERSON.name().equals(assessment.getString("speechAttribution"));
        }
        if (attributed) {
            feedback.append("发言人未经确认，禁止给任何人分配台词。");
            if (!facts.keyword.isEmpty()) {
                feedback.append("本轮完全放弃语音题眼，只写画面可见的具体打法、局面与战果。");
            }
        }
        return feedback.append("从原始材料重新构思，不重复被拒的说法。").toString();
    }

    /** 候选是有界外部批次；本地分配编号，结构与主体必须正确，缺少连杀依据的单条文案不进入评审。 */
    private static List<Draft> decodeDrafts(JSONObject reply, Facts facts, Set<String> rejected) throws IOException {
        Object raw = reply.get("candidates");
        if (!(raw instanceof JSONArray) || ((JSONArray) raw).size() > MAX_DRAFTS) {
            throw new IOException("Invalid headline candidate batch");
        }
        List<Draft> result = new ArrayList<>();
        Set<String> bodies = new HashSet<>();
        for (Object item : (JSONArray) raw) {
            if (!(item instanceof JSONObject)) { throw new IOException("Invalid headline candidate"); }
            JSONObject candidate = (JSONObject) item;
            if (!(candidate.get("title") instanceof String) || !facts.focusId.equals(candidate.get("focusId"))) { throw new IOException("Invalid headline focus"); }
            String body = candidate.getString("title").trim();
            if (body.isEmpty() || body.codePointCount(0, body.length()) > MAX_BODY_LENGTH || body.matches("(?s).*\\p{Cntrl}.*")
                    || !bodies.add(body)) { throw new IOException("Invalid headline body"); }
            List<String> reasons = facts.rejections(body);
            if (!reasons.isEmpty()) { rejected.addAll(reasons); continue; }
            result.add(new Draft(String.format(Locale.ROOT, "title-%02d", result.size() + 1), body, facts.context.title(body)));
        }
        return Collections.unmodifiableList(result);
    }

    /** 一次盲审全部文案；代码仍独立否决无依据语音归属，只有来源与文案均通过的候选可被选择。 */
    private static Optional<Draft> select(JSONObject reply, List<Draft> candidates, Facts facts) throws IOException {
        if (!(reply.get("assessments") instanceof JSONArray) || !(reply.get("rankedTitleIds") instanceof JSONArray)) {
            throw new IOException("Invalid headline assessments");
        }
        Map<String, Draft> available = new LinkedHashMap<>();
        for (Draft draft : candidates) { available.put(draft.id, draft); }
        Set<String> seen = new HashSet<>(), valid = new HashSet<>();
        boolean anyGrounded = false;
        for (Object item : reply.getJSONArray("assessments")) {
            if (!(item instanceof JSONObject)) { throw new IOException("Invalid headline assessment"); }
            JSONObject check = (JSONObject) item;
            String id = check.getString("titleId");
            if (!available.containsKey(id) || !seen.add(id)) { throw new IOException("Invalid headline assessment reference"); }
            boolean source = grounded(check, facts);
            check.put("sourceValidated", source);
            anyGrounded |= source;
            HookType hook;
            try { hook = HookType.valueOf(check.getString("hookType")); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid headline hook", invalid); }
            if (source && check.getBooleanValue("engaging") && (hook == HookType.OPERATION_DETAIL
                    || hook == HookType.INTERACTION || hook == HookType.REVERSAL)) { valid.add(id); }
        }
        if (seen.size() != available.size()) { throw new IOException("Missing headline assessment"); }
        reply.put("sourceValidated", anyGrounded);
        Set<String> ranked = new HashSet<>();
        Draft selected = null;
        for (Object id : reply.getJSONArray("rankedTitleIds")) {
            if (!(id instanceof String) || !available.containsKey(id) || !ranked.add((String) id)) { throw new IOException("Invalid headline ranking"); }
            if (selected == null && valid.contains(id)) { selected = available.get(id); }
        }
        return Optional.ofNullable(selected);
    }

    /** 语音归属缺少身份依据时由代码否决；引用只能来自这一段实际保留的一手材料。 */
    private static boolean grounded(JSONObject check, Facts facts) throws IOException {
        if (!(check.get("grounded") instanceof Boolean) || !(check.get("engaging") instanceof Boolean)
                || !(check.get("reason") instanceof String) || !(check.get("hookType") instanceof String) || !(check.get("speechAttribution") instanceof String)
                || !(check.get("evidenceIds") instanceof List)) { throw new IOException("Invalid headline check schema"); }
        SpeechAttribution attribution;
        try { attribution = SpeechAttribution.valueOf(check.getString("speechAttribution")); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid headline speech attribution", invalid); }
        Set<String> seen = new HashSet<>();
        for (Object id : check.getJSONArray("evidenceIds")) {
            if (!(id instanceof String) || !seen.add((String) id)
                    || (!facts.images.containsKey(id) && !facts.speechIndex.containsKey(id))) {
                throw new IOException("Invalid headline source reference");
            }
        }
        if (check.getBooleanValue("grounded") && seen.isEmpty()) { throw new IOException("Missing headline source reference"); }
        return check.getBooleanValue("grounded") && attribution == SpeechAttribution.NONE_OR_UNSPECIFIED
                && (!facts.images.isEmpty() || seen.contains(facts.coreEvidenceId));
    }

    /** 保留核心锚点并补充被引用的中间过程，避免仅凭首尾和结算图撰稿；所有图必须在实际输出内。 */
    private static Map<String, ImageEvidence> headlineImages(HighlightClipReview clip) throws IOException {
        List<Map.Entry<String, ImageEvidence>> available = new ArrayList<>(clip.getInputIndex().entrySet());
        available.sort(Comparator.comparingDouble(entry -> entry.getValue().getPts()));
        List<ImageEvidence> keys = clip.keyImages();
        Map<String, ImageEvidence> selected = new LinkedHashMap<>();
        List<Map.Entry<String, ImageEvidence>> process = new ArrayList<>();
        List<VideoInterval> intervals = clip.getOutputIntervals();
        List<String> processIds = clip.getDecision().getAction().getEvidenceIds();
        for (Map.Entry<String, ImageEvidence> entry : available) {
            double pts = entry.getValue().getPts();
            boolean retained = intervals.stream().anyMatch(range -> pts >= range.getSecondFromVideoStart() && pts < range.getSecondToVideoEnd());
            if (!retained) { continue; }
            if (keys.contains(entry.getValue())) { selected.put(entry.getKey(), entry.getValue()); }
            else if (processIds.contains(entry.getKey())) { process.add(entry); }
        }
        int slots = MAX_HEADLINE_IMAGES - selected.size();
        for (int slot = 0; slot < slots && !process.isEmpty(); slot++) {
            Map.Entry<String, ImageEvidence> entry = process.get((int)Math.round((process.size() - 1) * slot / Math.max(1d, slots - 1)));
            selected.putIfAbsent(entry.getKey(), entry.getValue());
        }
        Map<String, ImageEvidence> ordered = new LinkedHashMap<>();
        for (Map.Entry<String, ImageEvidence> entry : available) {
            if (selected.containsKey(entry.getKey())) { ordered.put(entry.getKey(), entry.getValue()); }
        }
        return Collections.unmodifiableMap(ordered);
    }

    /** 按实际保留时长分配补帧，覆盖每段中间过程；不受上游提案只引用首尾图片的偏差影响。 */
    private Map<String, ImageEvidence> sceneImages(HighlightClipReview clip, File directory) throws IOException {
        Map<String, ImageEvidence> result = new LinkedHashMap<>(headlineImages(clip));
        List<VideoInterval> intervals = clip.getOutputIntervals();
        int remaining = MAX_SCENE_IMAGES - result.size();
        int[] slots = new int[intervals.size()];
        Arrays.fill(slots, 1);
        for (int count = intervals.size(); count < remaining; count++) {
            int longest = 0;
            for (int index = 1; index < intervals.size(); index++) {
                double length = intervals.get(index).getSecondToVideoEnd() - intervals.get(index).getSecondFromVideoStart();
                double previous = intervals.get(longest).getSecondToVideoEnd() - intervals.get(longest).getSecondFromVideoStart();
                if (length / slots[index] > previous / slots[longest]) { longest = index; }
            }
            slots[longest]++;
        }
        for (int index = 0; index < intervals.size(); index++) {
            VideoInterval range = intervals.get(index);
            double from = range.getSecondFromVideoStart(), to = range.getSecondToVideoEnd();
            double step = Math.max(MIN_SCENE_INTERVAL_SECONDS, (to - from) / slots[index]);
            double sampleFrom = from + Math.min(step, to - from) / 2;
            List<FfmpegFrameExtractor.EvidenceFrame> sampled = frames.evidence(clip.getSource(), sampleFrom, to, step,
                    new File(directory, String.format(Locale.ROOT, "range-%02d", index + 1)));
            if (sampled.isEmpty()) { throw new IOException("Missing headline scene frames"); }
            for (FfmpegFrameExtractor.EvidenceFrame frame : sampled) {
                if (result.size() >= MAX_SCENE_IMAGES) { break; }
                if (frame.getPts() < from || frame.getPts() >= to) { throw new IOException("Headline frame outside output"); }
                String id = String.format(Locale.ROOT, "scene-%03d", result.size() + 1);
                result.put(id, new ImageEvidence(frame.getPts(), frame.getImage().toString(), imageDigest(Files.readAllBytes(frame.getImage().toPath()))));
            }
        }
        List<Map.Entry<String, ImageEvidence>> ordered = new ArrayList<>(result.entrySet());
        ordered.sort(Comparator.comparingDouble(entry -> entry.getValue().getPts()));
        Map<String, ImageEvidence> chronological = new LinkedHashMap<>();
        for (Map.Entry<String, ImageEvidence> entry : ordered) { chronological.put(entry.getKey(), entry.getValue()); }
        return Collections.unmodifiableMap(chronological);
    }

    /** 图片文字保持与原图编号绑定，只辅助辨认 HUD，不将模型复述作为游戏事实。 */
    private Map<String, List<String>> screenTexts(Map<String, ImageEvidence> images) throws IOException {
        List<byte[]> contents = new ArrayList<>();
        List<String> names = new ArrayList<>();
        Map<String, Integer> positions = new HashMap<>();
        for (Map.Entry<String, ImageEvidence> entry : images.entrySet()) {
            if (positions.putIfAbsent(entry.getValue().getSha256(), contents.size()) != null) { continue; }
            contents.add(Files.readAllBytes(new File(entry.getValue().getImage()).toPath()));
            names.add(entry.getKey() + ".jpg");
        }
        List<List<OcrTextDetection>> recognized = streamDetectClient.recognizeBatch(contents, names);
        if (recognized == null || recognized.size() != contents.size()) { throw new IOException("Incomplete headline OCR batch"); }
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (String id : images.keySet()) {
            List<OcrTextDetection> rows = recognized.get(positions.get(images.get(id).getSha256()));
            if (rows == null) { throw new IOException("Missing headline OCR result"); }
            List<String> texts = new ArrayList<>();
            for (OcrTextDetection row : rows) {
                if (row.getScore() >= MIN_SCREEN_CONFIDENCE && row.getText() != null && !texts.contains(row.getText())
                        && texts.size() < MAX_SCREEN_TEXTS) { texts.add(row.getText()); }
            }
            result.put(id, Collections.unmodifiableList(texts));
        }
        return Collections.unmodifiableMap(result);
    }

    @Getter @AllArgsConstructor
    private static final class Draft {
        private final String id;
        private final String body;
        private final String fullTitle;
    }

    public enum Origin { GENERATED, MODEL_UNAVAILABLE, DRAFT_REJECTED, REFINEMENT_FAILED }
    private enum SpeechAttribution { NONE_OR_UNSPECIFIED, CREATOR_OR_IDENTIFIED_PERSON }
    private enum HookType { OPERATION_DETAIL, INTERACTION, REVERSAL, RESULT_RESTATEMENT, REDUNDANT_PHRASE, NONE }

    @Getter @AllArgsConstructor
    public static final class Headline {
        private final String title;
        private final Origin origin;
        private final String focusId;
        private final String signature;
    }

    @Getter
    private static final class Facts {
        private final HighlightContentContext context;
        private final String focusId;
        private final String keyword;
        private final String coreEvidenceId;
        private final HighlightFocus focus;
        private final int bodyLimit;
        private final String verifiedActionCreator;
        private final int kills;
        private final int deaths;
        private final String ending;
        private final List<HighlightEvidence.Event> events;
        private final List<HighlightEvidence.LifeObservation> lifeObservations;
        private final List<HighlightEvidence.SpeechEvidence> speech;
        @JSONField(serialize = false)
        private final List<String> echoedSpeechIds = new ArrayList<>();
        @JSONField(serialize = false)
        private final Map<String, HighlightEvidence.SpeechEvidence> speechIndex;
        @JSONField(serialize = false)
        private Map<String, ImageEvidence> images;
        private Map<String, List<String>> screenTexts;

        /** 同一处判定负责拦截和修订反馈，保留一条文案的所有问题，避免只改措辞后再次被拒。 */
        private List<String> rejections(String body) {
            List<String> reasons = new ArrayList<>();
            if (body.isEmpty() || body.length() > bodyLimit) { reasons.add("正文长度应在1到" + bodyLimit + "字之间。"); }
            if (body.contains(context.titlePrefix())) { reasons.add("正文不重复游戏和主播前缀。"); }
            if (!HighlightClipReview.allowsComboText(body, keyword)) { reasons.add("没有对应连杀称号的证据。"); }
            if (body.matches(".*(?:杀|带走)[\\p{Nd}两二三四五]+[名个]?人.*")) { reasons.add("只确认击杀次数，不能推断不同人数。"); }
            if (body.matches(".*(?:拆包|拆除|拆掉|拆弹).*") && events.stream().noneMatch(row ->
                    "defusing".equals(row.getKind()) && (body.contains("队友") ? "teammate" : "self").equals(row.getActor()))) {
                reasons.add("无法确认拆包人，本轮不要写拆包。");
            }
            if (body.matches(".*(?:孤身|独自|队友全(?:倒|死|灭)|只剩自己|单人拆包).*")
                    && events.stream().anyMatch(row -> "teammate".equals(row.getActor()))) {
                reasons.add("同一回合仍有队友参与。");
            }
            if (body.matches(".*(?:残血|丝血).*") && lifeObservations.stream().noneMatch(HighlightEvidence.LifeObservation::isLowHealth)) {
                reasons.add("没有低血量证据，不写残血或丝血。");
            }
            if (SNAPSHOT_QUANTITY.matcher(body).find() || body.matches(".*(?:刚说完就|靠这招|一打[二三四五]|1[Vv][2-5]).*")) {
                reasons.add(SNAPSHOT_REJECTION);
            }
            Matcher quote = Pattern.compile("[“「\\\"]([^”」\\\"]+)[”」\\\"]").matcher(body);
            while (quote.find()) {
                String words = quote.group(1);
                if (speech.stream().noneMatch(line -> line.getText().contains(words))) { reasons.add("引号内不是保留的原话。"); }
            }
            return reasons;
        }

        private Facts(HighlightContentContext context, HighlightClipReview clip) throws IOException {
            this.context = context;
            bodyLimit = Math.min(MAX_BODY_LENGTH, MAX_TITLE_LENGTH - context.titlePrefix().length());
            focusId = clip.getClipId();
            keyword = clip.headlineKeyword();
            boolean dialogue = clip.isDialogueDriven();
            Decision decision = clip.getDecision();
            String core = decision.getCoreEvidenceId();
            focus = clip.getFocus();
            if (focus != null && clip.getOutputIntervals().stream().noneMatch(segment ->
                    segment.getSecondFromVideoStart() <= focus.getFrom() && segment.getSecondToVideoEnd() >= focus.getTo())) {
                throw new IOException("Headline focus was omitted from the final cut");
            }
            HighlightEvidence output = clip.outputEvidence();
            kills = dialogue ? 0 : output.getObservedSelfKills();
            deaths = dialogue ? 0 : output.getObservedSelfDeaths();
            ending = dialogue ? "unknown" : output.lifeStateAt(clip.getEnd());
            events = dialogue ? Collections.emptyList() : output.getEvents();
            boolean own = events.stream().anyMatch(HighlightEvidence.Event::isEligibleSelf) || !output.getLifeObservations().isEmpty();
            verifiedActionCreator = "self".equals(decision.getActor()) && own ? context.getCreator() : null;
            List<HighlightEvidence.LifeObservation> life = new ArrayList<>();
            for (HighlightEvidence.LifeObservation observation : output.getLifeObservations()) {
                if (observation.getPts() >= clip.getStart() && observation.getPts() <= clip.getEnd()) { life.add(observation); }
            }
            lifeObservations = dialogue ? Collections.emptyList() : Collections.unmodifiableList(life);
            Map<String, HighlightEvidence.SpeechEvidence> index = new LinkedHashMap<>();
            List<HighlightEvidence.SpeechEvidence> lines = new ArrayList<>();
            Set<String> echoed = new HashSet<>();
            for (HighlightEvidence.SpeechEvidence line : output.echoedSpeech()) { echoed.add(line.getId()); }
            List<String> citedSpeech = decision.getAction().getSpeechEvidenceIds();
            for (HighlightEvidence.SpeechEvidence line : output.getSpeechEvidence()) {
                // 原声驱动的笑点只交付审片引用的句子，不能让事后评论替换铺垫。
                if (citedSpeech != null && !citedSpeech.isEmpty() && !citedSpeech.contains(line.getId())) { continue; }
                String id = String.format(Locale.ROOT, "speech-%03d", lines.size() + 1);
                if (dialogue && line.getId().equals(decision.getAction().getComicBasis().getPayoffId())) { core = id; }
                index.put(id, line);
                if (echoed.contains(line.getId())) { echoedSpeechIds.add(id); }
                lines.add(new HighlightEvidence.SpeechEvidence(id, line.getStart(), line.getEnd(), line.getText()));
            }
            coreEvidenceId = core;
            speech = Collections.unmodifiableList(lines);
            speechIndex = Collections.unmodifiableMap(index);
        }
    }

}
