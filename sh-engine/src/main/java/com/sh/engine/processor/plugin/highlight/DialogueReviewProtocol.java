package com.sh.engine.processor.plugin.highlight;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.engine.model.highlight.core.HighlightClipReview.*;
import com.sh.engine.model.highlight.core.HighlightContentContext;
import com.sh.engine.model.highlight.core.HighlightEvidence;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.io.IOException;
import java.util.*;

/** 对白专用输入及引用协议；短编号只在本次请求内使用，进入领域结果前恢复原始语句身份。 */
public final class DialogueReviewProtocol {
    public static final String VERSION = "source-dialogue-v6";
    private static final int MAX_PROPOSALS = 2;
    private static final int MAX_VISUAL_LINES = 2;
    private static final int MAX_CHAT_REACTIONS = 24;
    private static final String INSTRUCTIONS = "核对原始转写、评论与本人事件，判断有明确铺垫和回应的笑点。"
            + "可以保留互相拆台、意外应答、角色倒置、误解被揭穿或文字双关；普通报点、战术指挥、信息确认、输赢抱怨不因弹幕热闹变成笑点。"
            + "转写可能有错且不区分说话人，不能认定某句出自主播，不能推断语气、心理或笑声，含义不清的词不要编造解释。"
            + "可提名被实际操作推翻的事前判断和事后回应，单有输赢、时间相邻或事后复盘不构成反差。通读所有语句，保留铺垫、兑现及影响意思的否定和纠正；不选中间无关闲聊。"
            + "语句只引用本次提供的line编号，不复写原文或时间，不返回自由文本解释。"
            + "每条判定格式为{outcome:highlight/not_highlight/insufficient_evidence,score:0到10,"
            + "contrastKind:RETORT/EXPOSED_MISUNDERSTANDING/ROLE_REVERSAL/WORDPLAY,"
            + "speechEvidenceIds:[讲清这处机锋必需的完整原句编号],setupId:铺垫语句编号,payoffId:兑现语句编号}。"
            + "outcome=highlight需要具体机锋、score>=7、至少两句原文，且setupId/payoffId都在speechEvidenceIds；未知用insufficient_evidence，普通用not_highlight。"
            + "不得把多项普通状态按时间出现就称为反转。";

    @Getter private final Map<String, SpeechEvidence> speechIndex;
    private final Input input;
    private final HighlightEvidence evidence;

    public DialogueReviewProtocol(HighlightEvidence evidence, HighlightContentContext context) {
        this.evidence = Objects.requireNonNull(evidence, "Missing dialogue evidence");
        Objects.requireNonNull(context, "Missing content context");
        Map<String, SpeechEvidence> index = new LinkedHashMap<>();
        List<SpeechEvidence> supplied = new ArrayList<>();
        Set<String> sources = new HashSet<>();
        for (SpeechEvidence line : evidence.getSpeechEvidence()) {
            if (line.getStart() >= line.getEnd()) { throw new IllegalArgumentException("Invalid source speech timing"); }
            if (line.getStart() < evidence.getContextStart() || line.getEnd() > evidence.getContextEnd()
                    || line.getText() == null || line.getText().trim().isEmpty()
                    || !sources.add(line.getId())) { continue; }
            String alias = String.format(Locale.ROOT, "line-%03d", supplied.size() + 1);
            index.put(alias, line);
            supplied.add(new SpeechEvidence(alias, line.getStart(), line.getEnd(), line.getText()));
        }
        speechIndex = Collections.unmodifiableMap(index);
        input = new Input(context, Collections.unmodifiableList(supplied), evidence.chatReactions(MAX_CHAT_REACTIONS), evidence.getEvents());
    }

    /** 发现有界机锋候选；没有笑点时仍明确区分普通对白与证据不足。 */
    public String overviewPrompt() {
        return INSTRUCTIONS + "本轮发现最多两处独立机锋，铺垫与回应之间不超过60秒，避免切掉前后纠正语句。另选最多两句值得看画面确认的铺垫或反应，"
                + "结合游戏事件和评论时间找可能被后续画面推翻的承诺、判断或意外反应。只给原句编号，普通报点不用选。"
                + "返回JSON {reviews:[判定],visualLineIds:[line编号]}。没有独立机锋时reviews只给一条非亮点判定，"
                + "仍可提供画面线索，无线索用空数组。" + JSON.toJSONString(input);
    }

    /** 语音只提供取帧线索，时间必须来自本次原句，不能直接决定剪辑起止。 */
    public List<SpeechEvidence> visualCues(JSONObject response) throws IOException {
        if (!response.containsKey("visualLineIds")) { return Collections.emptyList(); }
        Object aliases = response.get("visualLineIds");
        if (!(aliases instanceof List)) {
            throw new IOException("Invalid visual cue list");
        }
        List<SpeechEvidence> lines = new ArrayList<>();
        for (Object alias : (List<?>) aliases) {
            SpeechEvidence line = speechIndex.get(alias);
            if (line == null || lines.contains(line)) { throw new IOException("Invalid visual cue reference"); }
            lines.add(line);
        }
        // 限制取帧成本，不让多给的有效线索中断整场；截断前仍要核实每个引用。
        return lines.subList(0, Math.min(lines.size(), MAX_VISUAL_LINES));
    }

    /** 只复核一处原始对白，检查删减后是否仍完整表达铺垫、兑现和纠正。 */
    public String detailPrompt(Map<String, ImageEvidence> images) {
        List<String> results = new ArrayList<>();
        List<String> overlaps = new ArrayList<>();
        for (Map.Entry<String, ImageEvidence> entry : images.entrySet()) {
            double pts = entry.getValue().getPts();
            if (!evidence.dialogueResultAt(pts)) { continue; }
            results.add(entry.getKey());
            // 发言与战果重叠时，给出明确的后续原句范围，避免模型把采样时间取整。
            if (input.speechEvidence.stream().noneMatch(line -> line.getStart() <= pts && pts < line.getEnd())) { continue; }
            List<String> later = new ArrayList<>();
            for (SpeechEvidence line : input.speechEvidence) {
                if (line.getStart() > pts) { later.add(line.getId()); }
            }
            overlaps.add("gameFrameId=" + entry.getKey() + " 可选payoffId=" + later);
        }
        String guidance = results.isEmpty() ? "没有可核实的本人结果图，只能保留独立成趣的对白。"
                : "区分独立对白与依赖画面的游戏反差。若去掉中间操作便无法理解后面的反应，"
                + "须核对事前判断、与其矛盾的本人实际战果及事后针对该结果的回应。三者都成立时，"
                + "在该条判定中额外填写gameFrameId，引用铺垫结束后、回应开始前的一张本人战果图片编号，限" + results
                + "。此时将连续保留整个过程，" + (overlaps.isEmpty() ? "优先用最早能讲清结果的直接回应，" : "")
                + "避免拖入无关等待和后续闲聊。"
                + "与战果无关的聊天、互相拆台或双关省略gameFrameId，仍按原句跳剪。因果或主体不清时不要强行关联。";
        return INSTRUCTIONS + guidance + "本轮只复核这一处完整语义，返回JSON {reviews:[恰好一条判定]}。"
                + HighlightModelClient.GRADE_INSTRUCTIONS
                + "检查删去中间等待是否改变意思，不因已经提出候选就认定有趣。" + JSON.toJSONString(input)
                + (overlaps.isEmpty() ? "" : "\n下列战果图与发言重叠，引用时payoffId必须从对应的战果后原句中选取：" + overlaps
                + "。此时连续回应要在speechEvidenceIds保留完整原句，payoffId用最后一句直接点明反差的原句。没有符合条件的回应则不认定游戏反差。");
    }

    /** 文字初审没有输入图片，不能用臆造的图片编号改变后续取帧范围。 */
    public List<Decision> decodeProposals(JSONObject response) throws IOException {
        List<Decision> proposals = decodeBatch(response);
        for (Decision proposal : proposals) {
            if (proposal.isHighlight() && proposal.getAction().getComicBasis().getGameFrameId() != null) {
                throw new IOException("Unexpected game frame in a text-only proposal");
            }
        }
        return proposals;
    }

    /** JSON仅留在外部响应边界；原始转写由本对象的索引解析，不让模型生成源身份或时间。 */
    private List<Decision> decodeBatch(JSONObject response) throws IOException {
        if (response == null || !(response.get("reviews") instanceof List) || response.getJSONArray("reviews").isEmpty()
                || response.getJSONArray("reviews").size() > MAX_PROPOSALS) { throw new IOException("Invalid dialogue review batch"); }
        List<Decision> result = new ArrayList<>();
        for (Object row : response.getJSONArray("reviews")) {
            if (!(row instanceof JSONObject)) { throw new IOException("Invalid dialogue review item"); }
            Decision decision = decode((JSONObject) row);
            result.add(decision);
        }
        return Collections.unmodifiableList(result);
    }

    /** 细看必须恰好返回一条结论，不能借一次复核扩张为新的候选批次。 */
    public Decision decodeDetail(JSONObject response) throws IOException {
        List<Decision> result = decodeBatch(response);
        if (result.size() != 1) { throw new IOException("Expected one dialogue detail review"); }
        return result.get(0);
    }

    private Decision decode(JSONObject row) throws IOException {
        String outcome = HighlightModelClient.outcome(row);
        HighlightModelClient.validateGrades(row);
        if (!(row.get("score") instanceof Number)) { throw new IOException("Missing dialogue score"); }
        double score = row.getDoubleValue("score");
        if (!Double.isFinite(score) || score < 0 || score > 10) { throw new IOException("Invalid dialogue score"); }
        Decision result = new Decision();
        result.setOutcome(outcome); result.setScore(score); result.setActor("unknown");
        result.setGrades(row.getObject("grades", int[].class));
        result.setKind(result.isHighlight() ? Kind.COMIC_MOMENT : Kind.ORDINARY);
        result.setReason("Dialogue review: " + outcome);
        if (!result.isHighlight()) { return result; }
        if (!(row.get("contrastKind") instanceof String)) { throw new IOException("Missing dialogue contrast kind"); }
        ContrastKind contrast;
        try { contrast = ContrastKind.valueOf(row.getString("contrastKind")); }
        catch (IllegalArgumentException invalid) { throw new IOException("Unknown dialogue contrast kind", invalid); }
        if (!(row.get("speechEvidenceIds") instanceof List)) { throw new IOException("Missing dialogue source references"); }
        List<String> refs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object alias : row.getJSONArray("speechEvidenceIds")) {
            String id = sourceId(alias);
            if (!seen.add(id)) { throw new IOException("Repeated dialogue source reference"); }
            refs.add(id);
        }
        if (refs.size() < 2) { throw new IOException("Incomplete dialogue source exchange"); }
        ComicBasis basis = new ComicBasis(); basis.setRelation(ComicRelation.DIALOGUE_EXCHANGE);
        basis.setSetupId(sourceId(row.get("setupId"))); basis.setPayoffId(sourceId(row.get("payoffId")));
        if (row.get("gameFrameId") != null) {
            if (!(row.get("gameFrameId") instanceof String)) { throw new IOException("Invalid game frame reference"); }
            basis.setGameFrameId(row.getString("gameFrameId"));
        }
        if (speechIndex.get(row.getString("payoffId")).getStart() - speechIndex.get(row.getString("setupId")).getStart() > 60) {
            throw new IOException("Dialogue crosses the nomination window");
        }
        if (!refs.contains(basis.getSetupId()) || !refs.contains(basis.getPayoffId())) { throw new IOException("Dialogue basis is not retained"); }
        Action action = new Action(); action.setType(ActionType.DIALOGUE_PAYOFF);
        action.setDescription("Source dialogue contrast: " + contrast.name()); action.setEvidenceIds(Collections.emptyList());
        action.setSpeechEvidenceIds(Collections.unmodifiableList(refs)); action.setComicBasis(basis); result.setAction(action);
        return result;
    }

    /** 别名只接受索引中的完整键；不能靠前缀、相似文字或模型复写的时间猜测来源。 */
    private String sourceId(Object alias) throws IOException {
        SpeechEvidence source = alias instanceof String ? speechIndex.get(alias) : null;
        if (source == null) { throw new IOException("Unknown dialogue source alias"); }
        return source.getId();
    }

    private enum ContrastKind { RETORT, EXPOSED_MISUNDERSTANDING, ROLE_REVERSAL, WORDPLAY }

    @Getter @AllArgsConstructor
    private static final class Input {
        private final HighlightContentContext context;
        private final List<SpeechEvidence> speechEvidence;
        private final List<ChatReaction> chatReactions;
        private final List<Event> events;
    }
}
