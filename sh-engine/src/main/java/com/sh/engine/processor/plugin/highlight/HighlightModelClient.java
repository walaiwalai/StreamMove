package com.sh.engine.processor.plugin.highlight;

import com.sh.config.configuration.TaskMode;
import com.alibaba.fastjson.*;
import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.model.highlight.core.HighlightClipReview.ImageEvidence;
import com.sh.engine.service.LlmService;
import dev.langchain4j.data.message.*;
import lombok.*;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import javax.annotation.Resource;
import java.io.*;
import java.util.*;
import java.nio.file.Files;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;

/** 审片与文案共用的模型协议、完整响应检查及脱敏审计边界。 */
@Component
@TaskMode
public class HighlightModelClient {
    static final String GRADE_INSTRUCTIONS = "给出五个整数的grades数组[处境,变化,结果,连贯,回应]，各档须由所引编号支持。处境0不明1有开头2有挑战、压力或预期；变化0重复1普通动作2两次独立行动、目标变化或改变前文的回应3带压力或明确反差；结果0缺失1局部2代价、完成或完整回应；连贯0无关1有间隔2完整；回应0无1精确复述或直接回答。弹幕数量不加分。";
    @Resource private LlmService llm;
    @Value("${langchain4j.open-ai.model-name:}") private String requestedModel;
    @Value("${langchain4j.open-ai.base-url:}") private String baseUrl;

    /** 配置与模型别名参与阶段结果身份，不把别名当作服务实际返回版本。 */
    public String settingsIdentity() { return requestedModel + "@" + baseUrl; }

    public boolean isEnabled() { return llm.isEnabled(); }

    /** 视觉与对白都只请求 outcome。模型若仍输出旧字段，禁止把冲突结论当成入选。 */
    static String outcome(JSONObject reply) throws IOException {
        Object outcome = reply.get("outcome");
        if (!Arrays.asList("highlight", "not_highlight", "insufficient_evidence").contains(outcome)
                || reply.containsKey("keep") && !Objects.equals(reply.get("keep"), "highlight".equals(outcome))) {
            throw new IOException("Invalid review outcome");
        }
        return (String) outcome;
    }

    /** 五项分档只接受整数或等价的单个数字字符，禁止小数截断和隐式布尔转换。 */
    static void validateGrades(JSONObject reply) throws IOException {
        if (!reply.containsKey("grades")) { return; }
        Object raw = reply.get("grades");
        if (!(raw instanceof List) || ((List<?>) raw).size() != 5) { throw new IOException("Invalid review grades"); }
        for (Object item : (List<?>) raw) {
            if (!(item instanceof Integer) && !(item instanceof String && ((String) item).matches("[0-3]"))) {
                throw new IOException("Invalid review grade");
            }
        }
    }

    /** 审片与文案共用图片编号、真实 PTS、摘要和多模态内容构造，来源命名空间由调用者指定。 */
    public static Map<String, ImageEvidence> imageInputs(List<Frame> samples, List<Content> blocks, String namespace)
            throws IOException {
        Map<String, ImageEvidence> index = new LinkedHashMap<>();
        Map<String, String> sent = new LinkedHashMap<>();
        for (int number = 0; number < samples.size(); number++) {
            Frame sample = samples.get(number);
            File image = new File(sample.getImage());
            byte[] jpeg = Files.readAllBytes(image.toPath());
            String id = namespace + String.format(Locale.ROOT, "frame-%05d", number + 1);
            blocks.add(TextContent.from("图片编号=" + id + ",真实PTS=" + sample.getPts()));
            String digest = appendImage(blocks, sent, id, jpeg);
            index.put(id, new ImageEvidence(sample.getPts(), image.getCanonicalPath(), digest));
        }
        return index;
    }

    /** 同一请求中保留所有时刻和编号，只传一次完全相同的图片。 */
    private static String appendImage(List<Content> blocks, Map<String, String> sent, String id, byte[] jpeg) {
        String digest = imageDigest(jpeg);
        String previous = sent.putIfAbsent(digest, id);
        if (previous == null) {
            blocks.add(ImageContent.from(Base64.getEncoder().encodeToString(jpeg), "image/jpeg"));
        } else {
            blocks.add(TextContent.from("画面与" + previous + "完全相同"));
        }
        return digest;
    }

    /** 初审、精剪和恢复使用同一种图片摘要格式。 */
    static String imageDigest(byte[] jpeg) {
        return Base64.getEncoder().encodeToString(DigestUtils.sha256(jpeg));
    }

    /** 已编号的精剪和标题证据按索引顺序组装，保持画面、编号与时间一致。 */
    static List<Content> imageInputs(String prompt, Map<String, ImageEvidence> images) throws IOException {
        List<Content> blocks = new ArrayList<>();
        blocks.add(TextContent.from(prompt));
        Map<String, String> sent = new HashMap<>();
        for (Map.Entry<String, ImageEvidence> entry : images.entrySet()) {
            ImageEvidence image = entry.getValue();
            blocks.add(TextContent.from("图片编号=" + entry.getKey() + ",PTS=" + image.getPts()));
            byte[] jpeg = Files.readAllBytes(new File(image.getImage()).toPath());
            appendImage(blocks, sent, entry.getKey(), jpeg);
        }
        return blocks;
    }

    /** 请求前落输入索引，解析前落脱敏原始响应，任何失败均留在原请求目录。 */
    public JSONObject request(List<Content> blocks, Map<String, ImageEvidence> index, File directory, String phase, String version)
            throws IOException {
        List<String> text = new ArrayList<>();
        for (Content block : blocks) {
            if (block instanceof TextContent) {
                text.add(((TextContent) block).text());
            }
        }
        saveAudit(new File(directory, "request.json"),
                new RequestAudit(version, phase, requestedModel, index, text));
        // 每次调用覆盖旧响应，失败时不能把前一轮回复误关联到本次输入。
        saveAudit(
                new File(directory, "response.json"), Collections.singletonMap("state", "pending"));
        saveAudit(
                new File(directory, "validation.json"),
                Collections.singletonMap("state", "pending"));
        try {
            JSONObject response = llm.chat(blocks);
            saveAudit(new File(directory, "response.json"), response);
            if (response == null || !"STOP".equals(response.getString("finishReason"))) {
                throw new IOException("Incomplete multimodal model response");
            }
            String raw = response.getString("finalResponse");
            int from = raw == null ? -1 : raw.indexOf('{'),
                    to = raw == null ? -1 : raw.lastIndexOf('}');
            if (from < 0 || to <= from || !JSON.isValidObject(raw.substring(from, to + 1))) {
                throw new IOException("Model did not return valid JSON");
            }
            return JSON.parseObject(raw.substring(from, to + 1));
        } catch (IOException | RuntimeException error) {
            saveFailureAudit(directory, "call_failed", error);
            throw error;
        }
    }

    /** 审计写入失败附在原异常上，不能把模型或协议错误覆盖成另一个文件异常。 */
    public static void saveFailureAudit(File directory, String state, Exception failure) {
        try { saveAudit(new File(directory, "validation.json"), Collections.singletonMap("state", state)); }
        catch (IOException auditFailure) { failure.addSuppressed(auditFailure); }
    }

    /** 所有模型审计统一脱敏落盘，保留原响应结构、错误状态和验证结果。 */
    public static void saveAudit(File file, Object value) throws IOException {
        FileStoreUtil.saveAtomically(file, sanitized(JSON.toJSON(value)));
    }

    /** 递归保留 JSON 结构，敏感字段整值脱敏，字符串再按内容清理。 */
    private static Object sanitized(Object value) {
        if (value instanceof JSONObject) {
            JSONObject result = new JSONObject(true);
            for (Map.Entry<String, Object> entry : ((JSONObject) value).entrySet()) {
                result.put(
                        entry.getKey(),
                        entry.getKey()
                                        .matches(
                                                "(?i).*(token|authorization|cookie|password|api[_-]?key).*")
                                ? "[redacted]"
                                : sanitized(entry.getValue()));
            }
            return result;
        }
        if (value instanceof JSONArray) {
            JSONArray result = new JSONArray();
            for (Object item : (JSONArray) value) {
                result.add(sanitized(item));
            }
            return result;
        }
        return value instanceof String ? sanitize((String) value) : value;
    }

    /** 字符串内的链接查询、凭据和常见联系方式也脱敏，避免嵌套原始 JSON 泄露。 */
    private static String sanitize(String text) {
        return text.replaceAll("(?i)(https?://[^\\s\"?]+)\\?[^\\s\"]*", "$1?[redacted]")
                .replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._~+/-]+=*", "$1[redacted]")
                .replaceAll(
                        "(?i)((?:token|authorization|cookie|password|api[_-]?key)[\"\\s:=]+)[^\"\\s,}]+",
                        "$1[redacted]")
                .replaceAll("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}", "[redacted-email]")
                .replaceAll("(?<![0-9])1[3-9][0-9]{9}(?![0-9])", "[redacted-phone]");
    }

    /** 请求审计固定字段，原始服务响应另行脱敏保存。 */
    @Data
    @AllArgsConstructor
    private static class RequestAudit {
        private String promptVersion;
        private String phase;
        private String requestedModel;
        private Map<String, ImageEvidence> inputIndex;
        private List<String> text;
    }

}
