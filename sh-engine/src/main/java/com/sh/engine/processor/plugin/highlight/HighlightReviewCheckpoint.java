package com.sh.engine.processor.plugin.highlight;

import com.sh.config.configuration.TaskMode;
import com.sh.engine.model.highlight.VideoInterval;
import com.alibaba.fastjson.*;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.sh.config.utils.FileStoreUtil;
import com.sh.engine.model.asr.AsrSegment;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.model.highlight.core.HighlightEvidence.*;
import com.sh.engine.model.highlight.core.HighlightClipReview.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 单任务阶段结果的恢复边界；不维护任务状态，不跨输入或算法版本复用判断。 */
@Component
@TaskMode
public class HighlightReviewCheckpoint {
    /** 完成后只持久保留脱敏模型审计，原视频、图片与工作检查点均可精简。 */
    public void archiveAudits(File work, File target) throws IOException {
        Path base = work.toPath().toAbsolutePath().normalize();
        Path destination = target.toPath().toAbsolutePath();
        Files.createDirectories(destination.getParent());
        Path pending = Files.createTempFile(destination.getParent(), ".audit-", ".pending");
        try {
            try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(pending));
                    Stream<Path> paths = Files.walk(base)) {
                List<Path> audits = paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Arrays.asList("request.json", "response.json", "validation.json", "final.json", "speech-index.json").contains(path.getFileName().toString()))
                        .sorted().collect(Collectors.toList());
                for (Path file : audits) {
                    output.putNextEntry(new ZipEntry(base.relativize(file).toString().replace(File.separatorChar, '/')));
                    Files.copy(file, output); output.closeEntry();
                }
            }
            try (FileChannel file = FileChannel.open(pending, StandardOpenOption.WRITE)) { file.force(true); }
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            FileStoreUtil.forceDirectory(destination.getParent());
        } finally { Files.deleteIfExists(pending); }
    }

    /** 输入摘要、公开主体、规则/提示词与模型配置共同决定有效性。 */
    public String identity(String input, HighlightContentContext context, String rulesVersion, String model) {
        return DigestUtils.sha256Hex(
                input + ":" + JSON.toJSONString(context) + ":" + rulesVersion + ":" + model);
    }

    /** 只有匹配的完整阶段结果可复用；引用图片缺失或摘要不符时明确拒绝旧检查点。 */
    public Optional<List<HighlightClipReview>> load(File source, File directory, String identity) throws IOException {
        File file = new File(directory, "checkpoint.json");
        if (!file.isFile()) { return Optional.empty(); }
        JSONObject saved = read(file);
        if (!identity.equals(saved.getString("identity"))) { return Optional.empty(); }
        List<HighlightClipReview> result = new ArrayList<>();
        for (Object item : saved.getJSONArray("result")) { result.add(restore(source, (JSONObject) item)); }
        return Optional.of(result);
    }

    /** 结果与身份一次原子写入，不能把半批结果当完成阶段。 */
    public void save(File directory, String identity, List<HighlightClipReview> reviews) throws IOException {
        FileStoreUtil.saveAtomically(new File(directory, "checkpoint.json"), new SavedResult<>(identity, reviews, resultDigest(reviews)));
    }

    private JSONObject read(File file) throws IOException {
        try {
            JSONObject saved = JSON.parseObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (saved == null || !(saved.get("identity") instanceof String) || !(saved.get("result") instanceof JSONArray)
                    || !resultDigest(saved.getJSONArray("result")).equals(saved.getString("digest"))) {
                throw new IOException("Invalid highlight checkpoint schema");
            }
            return saved;
        } catch (JSONException invalid) { throw new IOException("Cannot parse highlight checkpoint", invalid); }
    }

    /** 校验阶段结果内容，合法 JSON 中的意外改动也不能成为有效恢复依据。 */
    private static String resultDigest(List<?> result) {
        return DigestUtils.sha256Hex(JSON.toJSONString(result,
                SerializerFeature.MapSortField));
    }

    /** 重建领域对象再次执行同一套不变量，审计中的 accepted 字段不作为判断依据。 */
    private HighlightClipReview restore(File source, JSONObject saved) throws IOException {
        if (!source.getCanonicalPath().equals(new File(saved.getString("source")).getCanonicalPath())) {
            throw new IOException("Checkpoint source identity mismatch");
        }
        JSONObject input = saved.getJSONObject("evidence");
        List<LifeObservation> life = new ArrayList<>();
        for (Object item : input.getJSONArray("lifeObservations")) {
            JSONObject row = (JSONObject) item;
            life.add(new LifeObservation(row.getDoubleValue("pts"), row.getInteger("health"), row.getInteger("maximumHealth"),
                    row.getInteger("respawnSeconds"), row.getObject("state", LifeState.class)));
        }
        HighlightEvidence evidence = new HighlightEvidence(input.getJSONArray("events").toJavaList(Event.class),
                input.getJSONArray("blockedIntervals").toJavaList(BlockedInterval.class), life);
        evidence.attachMedia(input.getDoubleValue("duration"), input.getString("file"),
                input.getJSONArray("asr").toJavaList(AsrSegment.class), input.getJSONArray("chat").toJavaList(ChatLine.class));
        evidence = evidence.forRange(input.getDoubleValue("contextStart"), input.getDoubleValue("contextEnd"));
        JSONObject origin = input.getJSONObject("timelineOrigin");
        if (origin != null) { evidence = evidence.withTimeline(new TimelineOrigin(origin.getString("recordingId"), origin.getDoubleValue("offset"))); }
        Map<String, ImageEvidence> images = restoreImages(saved.getJSONObject("inputIndex"));
        HighlightClipReview review = new HighlightClipReview(source, saved.getObject("decision", Decision.class),
                evidence, images, saved.getString("actionDirectory"));
        if (review.isAccepted() && !review.isDialogueDriven() && saved.get("outputIntervals") instanceof JSONArray) {
            List<VideoInterval> intervals = new ArrayList<>();
            for (Object item : saved.getJSONArray("outputIntervals")) {
                JSONObject row = (JSONObject) item;
                intervals.add(new VideoInterval(new File(row.getString("fromVideo")),
                        row.getDoubleValue("secondFromVideoStart"), row.getDoubleValue("secondToVideoEnd")));
            }
            if (!intervals.equals(review.getOutputIntervals())) { review = review.withOutputIntervals(intervals); }
        }
        if (review.isAccepted() != saved.getBooleanValue("accepted")
                || Math.abs(review.getStart() - saved.getDoubleValue("start")) > .000001
                || Math.abs(review.getEnd() - saved.getDoubleValue("end")) > .000001) {
            throw new IOException("Checkpoint review facts do not match current rules");
        }
        return review;
    }

    private Map<String, ImageEvidence> restoreImages(JSONObject saved) throws IOException {
        Map<String, ImageEvidence> images = new LinkedHashMap<>();
        for (String id : saved.keySet()) {
            JSONObject row = saved.getJSONObject(id);
            Path image = Paths.get(row.getString("image"));
            String digest = HighlightModelClient.imageDigest(Files.readAllBytes(image));
            if (!digest.equals(row.getString("sha256"))) { throw new IOException("Checkpoint image checksum mismatch"); }
            images.put(id, new ImageEvidence(row.getDoubleValue("pts"), image.toString(), digest));
        }
        return images;
    }

    @Getter @AllArgsConstructor
    private static final class SavedResult<T> {
        private final String identity;
        private final List<T> result;
        private final String digest;
    }
}
