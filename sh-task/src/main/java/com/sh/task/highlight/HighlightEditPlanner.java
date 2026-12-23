package com.sh.task.highlight;

import com.sh.task.model.HighlightContentContext;
import com.sh.task.model.HighlightClipReview;
import com.sh.task.model.HighlightEditPlan;
import com.sh.task.model.HighlightEvidence;
import com.alibaba.fastjson.*;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.sh.common.utils.FileStoreUtil;
import com.sh.task.model.VideoInterval;
import com.sh.task.model.HighlightClipReview.ImageEvidence;
import com.sh.task.model.HighlightEvidence.*;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.io.*;
import java.util.*;
import static com.sh.task.highlight.HighlightModelClient.saveAudit;

/** 为已核验场景提出自然跳剪；复用审片检查点，不维护第二套任务进度。 */
@Component
public class HighlightEditPlanner {
    private static final String VERSION = "protected-gaps-v4";
    private static final int MAX_CUTS = HighlightEditPlan.MAX_RANGES - 1;
    private static final String PROMPT = "只审这些可选空档。仅在给出的画面能确认整段属于等待、无关移动或重复界面时才允许删除。"
            + "不能跳过交手、台词、反应、目标进度或结果，不能制造说完立刻发生的假象。无法确认就保留。"
            + "只返回JSON {removeGapIds:[允许删除的gap编号]}，不得返回时间或其它字段。";
    @Resource
    private HighlightModelClient model;
    @Resource
    private HighlightReviewCheckpoint checkpoint;

    /** 先由一手证据确定外框及可能删除的空档，模型没有生成任意剪点的权限。 */
    public HighlightClipReview refine(HighlightClipReview clip, File work, HighlightContentContext context) throws IOException {
        if (!clip.isAccepted() || clip.isDialogueDriven()) { return clip; }
        List<VideoInterval> required = new ArrayList<>(HighlightEditPlan.requiredIntervals(clip));
        required.sort(Comparator.comparingDouble(VideoInterval::getSecondFromVideoStart));
        VideoInterval bounds = HighlightEditPlan.editingBounds(clip);
        double from = Math.max(bounds.getSecondFromVideoStart(), required.get(0).getSecondFromVideoStart() - 1);
        double to = from;
        Map<String, VideoInterval> gaps = new LinkedHashMap<>();
        for (VideoInterval range : required) {
            double next = range.getSecondFromVideoStart() - 1;
            if (next - to >= 4 && removable(clip.getEvidence(), to, next)) {
                gaps.put("gap-" + (gaps.size() + 1), new VideoInterval(clip.getSource(), to, next));
            }
            to = Math.max(to, range.getSecondToVideoEnd() + 1);
        }
        to = Math.min(bounds.getSecondToVideoEnd(), to);
        if (gaps.isEmpty()) {
            return HighlightEditPlan.complete(clip, Collections.singletonList(new VideoInterval(clip.getSource(), from, to)));
        }
        File directory = new File(work, "edit-plan/" + clip.getClipId());
        String identity = checkpoint.identity(FileStoreUtil.sha256(clip.getSource()), context, VERSION + JSON.toJSONString(clip,
                SerializerFeature.MapSortField, SerializerFeature.DisableCircularReferenceDetect), model.settingsIdentity());
        Optional<List<HighlightClipReview>> previous = checkpoint.load(clip.getSource(), directory, identity);
        if (previous.isPresent()) {
            if (previous.get().size() != 1) { throw new IOException("Invalid visual edit checkpoint size"); }
            return previous.get().get(0);
        }
        List<VideoInterval> approved = reviewGaps(clip, gaps, directory);
        List<VideoInterval> ranges = new ArrayList<>();
        for (VideoInterval gap : approved) {
            ranges.add(new VideoInterval(clip.getSource(), from, gap.getSecondFromVideoStart()));
            from = gap.getSecondToVideoEnd();
        }
        ranges.add(new VideoInterval(clip.getSource(), from, to));
        HighlightClipReview edited = HighlightEditPlan.complete(clip, ranges);
        saveAudit(new File(directory, "validation.json"), edited);
        checkpoint.save(directory, identity, Collections.singletonList(edited));
        return edited;
    }

    /** 缺少画面、跨越对白、连续动作或尚未解决的目标时保留整个间隔。 */
    private boolean removable(HighlightEvidence evidence, double start, double end) {
        if (evidence.getSpeechEvidence().stream().anyMatch(line -> line.getStart() < end && line.getEnd() > start)) { return false; }
        if (evidence.getBlockedIntervals().stream().anyMatch(row -> row.getStart() < end && row.getEnd() > start)) { return false; }
        boolean pending = false;
        for (Event event : evidence.getEvents()) {
            if (event.getFirstSeen() >= end) { break; }
            if (event.getFirstSeen() >= start || event.getLastSeen() > start) { return false; }
            if (Arrays.asList("planted", "defusing", "countdown", "downed").contains(event.getKind())) { pending = true; }
            if (event.isOutcome()) { pending = false; }
        }
        return !pending;
    }

    /** 空档按编号引用现有过程图片，只取最长的三个已确认空档，再恢复播放顺序。 */
    private List<VideoInterval> reviewGaps(HighlightClipReview clip, Map<String, VideoInterval> gaps, File directory)
            throws IOException {
        Map<String, ImageEvidence> images = new LinkedHashMap<>();
        Map<String, List<String>> references = new LinkedHashMap<>();
        for (Map.Entry<String, VideoInterval> gap : gaps.entrySet()) {
            VideoInterval range = gap.getValue();
            List<String> ids = new ArrayList<>();
            for (Map.Entry<String, ImageEvidence> image : clip.getInputIndex().entrySet()) {
                double at = image.getValue().getPts();
                if (at >= range.getSecondFromVideoStart() && at < range.getSecondToVideoEnd()) {
                    ids.add(image.getKey());
                    images.put(image.getKey(), image.getValue());
                }
            }
            if (ids.size() >= 2) { references.put(gap.getKey(), ids); }
        }
        if (references.isEmpty()) { return Collections.emptyList(); }
        String prompt = PROMPT + JSON.toJSONString(references) + JSON.toJSONString(clip.getEvidence().getSpeechEvidence());
        JSONObject reply = model.request(HighlightModelClient.imageInputs(prompt, images), images, directory, "visual_edit_plan", VERSION);
        if (reply.size() != 1 || !(reply.get("removeGapIds") instanceof JSONArray)) {
            throw new IOException("Invalid edit gap response");
        }
        List<VideoInterval> accepted = new ArrayList<>();
        for (Object id : reply.getJSONArray("removeGapIds")) {
            if (!(id instanceof String) || references.remove(id) == null) { throw new IOException("Invalid edit gap reference"); }
            accepted.add(gaps.get(id));
        }
        accepted.sort(Comparator.comparingDouble(row -> row.getSecondFromVideoStart() - row.getSecondToVideoEnd()));
        accepted = accepted.subList(0, Math.min(MAX_CUTS, accepted.size()));
        accepted.sort(Comparator.comparingDouble(VideoInterval::getSecondFromVideoStart));
        return accepted;
    }
}
