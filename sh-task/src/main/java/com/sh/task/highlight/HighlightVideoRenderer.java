package com.sh.task.highlight;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import com.sh.common.delivery.HighlightGame;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.utils.PictureFileUtil;
import com.sh.common.media.MediaCmd;
import com.sh.common.media.VideoSizeDetectCmd;
import com.sh.task.model.VideoInterval;
import com.sh.task.model.HighlightMask;
import com.sh.task.model.HighlightMaskPlan;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Task 按游戏版式合成精彩片段、蒙层、封面与成片标题。 */
@Component
@Slf4j
public class HighlightVideoRenderer {
    private static final String TITLE_FORMAT = "streammove-highlight-title-v1";
    private static final double DURATION_TOLERANCE_SECONDS = .25;
    private static final int COVER_SECONDS = 1;
    private static final int COVER_DELAY_MILLIS = COVER_SECONDS * 1000;
    private static final int VERTICAL_OUTPUT_WIDTH = 1080;
    private static final int VERTICAL_OUTPUT_HEIGHT = 1920;
    private static final int VERTICAL_GAME_WIDTH_RATIO = 8;
    private static final int VERTICAL_GAME_HEIGHT_RATIO = 9;
    private static final String VERTICAL_BACKGROUND_COLOR = "0x101218";
    private static final int MAX_BLUR_RADIUS = 20;
    private static final double MASK_DARKEN_OPACITY = 0.18;

    /** 合成预期时长只由保留区间和片头决定，不从合成结果倒推。 */
    public static double highlightDuration(List<VideoInterval> intervals) {
        return COVER_SECONDS + intervals.stream()
                .mapToDouble(interval -> interval.getSecondToVideoEnd() - interval.getSecondFromVideoStart()).sum();
    }

    /** ffprobe 只读取调用方声明的字段。 */
    private static JSONObject probe(File video, String fields) throws IOException, InterruptedException {
        return JSON.parseObject(MediaCmd.command("ffprobe", "-v", "error", "-show_entries", fields, "-of", "json", video.getAbsolutePath()));
    }

    /** 校验音视频轨、时长与完整解码，返回实测时长，避免粗剪再次探测同一文件。 */
    public static double validateClip(File clip, double expected) throws IOException, InterruptedException {
        JSONObject metadata = probe(clip, "format=duration:stream=codec_type,width,height,duration");
        double actual = metadata.getJSONObject("format").getDoubleValue("duration");
        boolean video = false, audio = false;
        for (Object value : metadata.getJSONArray("streams")) {
            JSONObject stream = (JSONObject) value;
            String type = stream.getString("codec_type");
            if (!"video".equals(type) && !"audio".equals(type)) { continue; }
            video |= "video".equals(type) && stream.getIntValue("width") > 0 && stream.getIntValue("height") > 0;
            audio |= "audio".equals(type);
            // 容器时长只反映最长轨，不能让完整的音轨掩盖视频缺帧。
            double duration = stream.getDoubleValue("duration");
            if (!Double.isFinite(duration) || duration <= 0 || Math.abs(duration - actual) > DURATION_TOLERANCE_SECONDS) {
                throw new IOException("Unexpected media track duration");
            }
        }
        if (!video || !audio || !Double.isFinite(actual) || actual <= 0
                || !Double.isFinite(expected) || Math.abs(actual - expected) > DURATION_TOLERANCE_SECONDS) {
            throw new IOException("Unexpected materialized clip duration");
        }
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", clip.toString(), "-f", "null", "-");
        return actual;
    }

    /** 标题随成片原子交付，参数数组保证引号等内容不被 shell 解释；音视频流直接复制。 */
    public static void writeTitle(File source, File target, String title) throws IOException, InterruptedException {
        if (source == null || target == null || title == null || title.trim().isEmpty()
                || source.getCanonicalFile().equals(target.getCanonicalFile())) {
            throw new IllegalArgumentException("Title remux requires nonempty text and a separate output");
        }
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", source.toString(), "-map", "0",
                "-c", "copy", "-metadata", "title=" + title, "-metadata", "comment=" + TITLE_FORMAT,
                "-movflags", "+faststart", target.toString());
        if (!title.equals(title(target))) { throw new IOException("Title metadata does not match rendered cover"); }
    }

    /** 只读本程序明确交付的标题，旧成片可能继承源片标题，不能拿它替换原封面文案。 */
    public static String title(File clip) throws IOException, InterruptedException {
        JSONObject metadata = probe(clip, "format_tags=title,comment");
        JSONObject format = metadata.getJSONObject("format");
        JSONObject tags = format == null ? null : format.getJSONObject("tags");
        if (tags == null || !TITLE_FORMAT.equals(tags.getString("comment"))) { return ""; }
        String title = tags.getString("title");
        if (title == null || title.trim().isEmpty()) { throw new IOException("Generated media title is missing"); }
        return title;
    }

    /** 英雄联盟使用竖版，其余游戏保留横版，蒙层始终在版式变换之前作用于源画面。 */
    public boolean mergeWithCover(List<VideoInterval> intervals, File targetVideo, HighlightCover cover,
                                  HighlightMaskPlan maskPlan, HighlightGame game) {
        boolean verticalLayout = game == HighlightGame.LOL;
        if (!validateHighlightIntervals(intervals, targetVideo)) {
            return false;
        }
        File tmpSaveDir = new File(targetVideo.getParent(), "tmp-h");
        if (!tmpSaveDir.isDirectory() && !tmpSaveDir.mkdirs()) {
            throw new StreamMoveException(
                    ErrorCode.HIGHLIGHT_ANALYSIS_ERROR,
                    "cannot create highlight merge directory: " + tmpSaveDir.getAbsolutePath());
        }
        File thumbnailFile = new File(tmpSaveDir, "h-thumbnail.png");
        VideoSizeDetectCmd detectCmd = new VideoSizeDetectCmd(intervals.get(0).getFromVideo().getAbsolutePath());
        detectCmd.execute(50);
        int width = detectCmd.getWidth();
        int height = detectCmd.getHeight();
        int outputWidth = verticalLayout ? VERTICAL_OUTPUT_WIDTH : width;
        int outputHeight = verticalLayout ? VERTICAL_OUTPUT_HEIGHT : height;
        int titleHeight = outputHeight;
        if (verticalLayout) {
            int cropWidth = Math.min(width, height * VERTICAL_GAME_WIDTH_RATIO / VERTICAL_GAME_HEIGHT_RATIO);
            int contentHeight = height * outputWidth / cropWidth;
            titleHeight = (outputHeight - contentHeight) / 2;
        }
        BufferedImage image = cover.hasFrame() ? cover.render(outputWidth, outputHeight)
                : titleOverlay(cover.getTitle(), outputWidth, outputHeight, titleHeight);
        writeCover(image, thumbnailFile);

        String verticalVideoFilter = verticalLayout ? buildVerticalVideoFilter(width, height) : null;
        List<String> command = buildHighlightInputCommand(intervals, thumbnailFile);
        String filter = buildHighlightFilter(intervals, maskPlan, width, height, verticalVideoFilter);
        Collections.addAll(command, "-filter_complex", filter, "-map", "[v_out]", "-map", "[a_out]", "-fps_mode", "vfr",
                "-c:v", "libx264", "-preset", "superfast", "-crf", "23", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-movflags", "+faststart", targetVideo.getAbsolutePath());
        return executeHighlightMerge(command, thumbnailFile, tmpSaveDir);
    }

    /** 竖版只在顶部留白绘制标题，横版沿用全幅标题和按空白换行。 */
    private static BufferedImage titleOverlay(String title, int width, int height, int titleHeight) {
        if (titleHeight <= 0 || titleHeight > height) { throw new IllegalArgumentException("Invalid title area"); }
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        boolean header = titleHeight < height;
        String text = title == null ? "" : title.trim();
        String lines = header ? text.replaceFirst("：", "：\n") : text.replaceAll("[\\t ]+", "\n");
        int fontSize = Math.max(PictureFileUtil.MIN_TITLE_FONT_SIZE, header ? titleHeight / 3 : height / 13);
        PictureFileUtil.drawTextWithVeil(image.getSubimage(0, 0, width, titleHeight), lines, fontSize,
                PictureFileUtil.TitleStyle.SHADOW);
        return image;
    }

    /** 将完整封面或原透明标题图层作为同一个片头输入。 */
    private static void writeCover(BufferedImage image, File target) {
        try {
            if (!ImageIO.write(image, "png", target)) {
                throw new StreamMoveException(ErrorCode.INVALID_PARAM, "PNG image encoder is unavailable");
            }
        } catch (IOException error) {
            throw new StreamMoveException(ErrorCode.INVALID_PARAM, "Cannot save video title image", error);
        }
    }

    /**
     * 校验待合并区间，非法区间不执行耗时转码。
     */
    private boolean validateHighlightIntervals(List<VideoInterval> intervals, File targetVideo) {
        if (CollectionUtils.isEmpty(intervals)) {
            log.info("empty video intervals, skip merge, target: {}", targetVideo.getAbsolutePath());
            return false;
        }
        for (VideoInterval interval : intervals) {
            if (interval.getSecondToVideoEnd() <= interval.getSecondFromVideoStart()) {
                log.error("invalid video interval, start: {}, end: {}, video: {}",
                        interval.getSecondFromVideoStart(), interval.getSecondToVideoEnd(),
                        interval.getFromVideo().getAbsolutePath());
                return false;
            }
        }
        return true;
    }

    /**
     * 为每个区间生成独立输入，并把封面图片追加为最后一个输入。
     */
    private List<String> buildHighlightInputCommand(List<VideoInterval> intervals, File thumbnailFile) {
        List<String> command = Lists.newArrayList("ffmpeg", "-nostdin", "-y", "-loglevel", "error");
        for (VideoInterval interval : intervals) {
            double duration = interval.getSecondToVideoEnd() - interval.getSecondFromVideoStart();
            Collections.addAll(command, "-ss", String.format(Locale.ROOT, "%.3f", interval.getSecondFromVideoStart()),
                    "-t", String.format(Locale.ROOT, "%.3f", duration), "-i", interval.getFromVideo().getAbsolutePath());
        }
        Collections.addAll(command, "-i", thumbnailFile.getAbsolutePath());
        return command;
    }

    /**
     * 构建蒙层、版式、标题及最终拼接滤镜，完整保留片段首尾动作。
     */
    private String buildHighlightFilter(List<VideoInterval> intervals,
                                        HighlightMaskPlan maskPlan,
                                        int width,
                                        int height,
                                        String verticalVideoFilter) {
        StringBuilder filter = new StringBuilder();
        HighlightVideoFilterSpec filterSpec = new HighlightVideoFilterSpec(
                maskPlan, width, height, verticalVideoFilter);
        for (int index = 0; index < intervals.size(); index++) {
            appendHighlightVideoFilter(filter, index, filterSpec);
            appendHighlightAudioFilter(filter, index);
        }
        appendHighlightConcatFilter(filter, intervals.size());
        return filter.toString();
    }

    /**
     * 保留完整动作与结局，单个区间仅做广告蒙层和可选竖版变换。
     */
    private void appendHighlightVideoFilter(StringBuilder filter,
                                            int inputIndex,
                                            HighlightVideoFilterSpec filterSpec) {
        String videoInputLabel = appendMaskFilters(
                filter, inputIndex, filterSpec.maskPlan,
                filterSpec.frameWidth, filterSpec.frameHeight);
        filter.append('[').append(videoInputLabel).append(']');
        if (filterSpec.verticalVideoFilter != null) {
            filter.append(filterSpec.verticalVideoFilter).append(',');
        }
        filter.append("format=yuv420p");
        // FFmpeg 7 的 setpts 会丢失输入帧率，tpad 必须先按原帧率生成封面。
        if (inputIndex == 0) {
            filter.append(",tpad=start_duration=").append(COVER_SECONDS).append(":start_mode=clone");
        }
        String outputLabel = inputIndex == 0 ? "v0_base" : "v" + inputIndex;
        filter.append(",setpts=PTS-STARTPTS[").append(outputLabel).append("];");
    }

    /**
     * 将单个区间音频统一为 48kHz 双声道，保留动作末尾原声。
     */
    private void appendHighlightAudioFilter(StringBuilder filter,
                                            int inputIndex) {
        filter.append('[').append(inputIndex).append(":a]")
                .append("asetpts=PTS-STARTPTS,aformat=sample_rates=48000:channel_layouts=stereo");
        if (inputIndex == 0) {
            filter.append(",adelay=").append(COVER_DELAY_MILLIS).append('|').append(COVER_DELAY_MILLIS);
        }
        filter.append("[a").append(inputIndex).append("];");
    }

    /**
     * 封面只覆盖前置的定格与静音，不遮挡原动作；随后拼接完整音视频区间。
     */
    private void appendHighlightConcatFilter(StringBuilder filter, int intervalCount) {
        filter.append("[v0_base][").append(intervalCount)
                .append(":v]overlay=enable='lt(t,").append(COVER_SECONDS)
                .append(")':format=auto:eof_action=repeat,format=yuv420p[v0];");
        for (int index = 0; index < intervalCount; index++) {
            filter.append("[v").append(index).append("][a").append(index).append(']');
        }
        filter.append("concat=n=").append(intervalCount).append(":v=1:a=1[v_out][a_out]");
    }

    /**
     * 执行最终转码，并确保临时封面及空工作目录得到清理。
     */
    private boolean executeHighlightMerge(List<String> command,
                                          File thumbnailFile,
                                          File tmpSaveDir) {
        MediaCmd processCmd = new MediaCmd(command);
        try {
            processCmd.execute(MediaCmd.MERGE_TIMEOUT_SECONDS);
            return processCmd.isNormalExit();
        } finally {
            FileUtils.deleteQuietly(thumbnailFile);
            String[] remainingFiles = tmpSaveDir.list();
            if (remainingFiles != null && remainingFiles.length == 0) {
                FileUtils.deleteQuietly(tmpSaveDir);
            }
        }
    }

    private static final class HighlightVideoFilterSpec {
        private final HighlightMaskPlan maskPlan;
        private final int frameWidth;
        private final int frameHeight;
        private final String verticalVideoFilter;

        private HighlightVideoFilterSpec(HighlightMaskPlan maskPlan,
                                         int frameWidth,
                                         int frameHeight,
                                         String verticalVideoFilter) {
            this.maskPlan = maskPlan;
            this.frameWidth = frameWidth;
            this.frameHeight = frameHeight;
            this.verticalVideoFilter = verticalVideoFilter;
        }
    }

    /**
     * 为单个 FFmpeg 视频输入依次叠加局部模糊区域，返回后续滤镜应消费的标签。
     */
    private String appendMaskFilters(StringBuilder filter,
                                     int inputIndex,
                                     HighlightMaskPlan maskPlan,
                                     int frameWidth,
                                     int frameHeight) {
        String sourceLabel = inputIndex + ":v";
        if (maskPlan == null || maskPlan.isEmpty()) {
            return sourceLabel;
        }
        for (int maskIndex = 0; maskIndex < maskPlan.getMasks().size(); maskIndex++) {
            HighlightMask mask = maskPlan.getMasks().get(maskIndex);
            int x = mask.pixelX(frameWidth);
            int y = mask.pixelY(frameHeight);
            int width = mask.pixelWidth(frameWidth);
            int height = mask.pixelHeight(frameHeight);
            // 兼容 4:2:0 色度平面：半径须严格小于其半边长，不能在小蒙层上取到上界。
            int blurRadius = Math.max(0,
                    Math.min(MAX_BLUR_RADIUS, (Math.min(width, height) / 2 - 1) / 2));
            String labelPrefix = "mask" + inputIndex + '_' + maskIndex;
            filter.append('[').append(sourceLabel).append("]split=2[")
                    .append(labelPrefix).append("base][")
                    .append(labelPrefix).append("blur];[")
                    .append(labelPrefix).append("blur]crop=")
                    .append(width).append(':').append(height).append(':')
                    .append(x).append(':').append(y)
                    .append(",boxblur=luma_radius=").append(blurRadius)
                    .append(":luma_power=3:chroma_radius=").append(blurRadius)
                    .append(":chroma_power=3[").append(labelPrefix).append("patch];[")
                    .append(labelPrefix).append("base][")
                    .append(labelPrefix).append("patch]overlay=")
                    .append(x).append(':').append(y).append(":format=auto,")
                    .append("drawbox=x=").append(x).append(":y=").append(y)
                    .append(":w=").append(width).append(":h=").append(height)
                    .append(":color=black@").append(MASK_DARKEN_OPACITY)
                    .append(":t=fill[").append(labelPrefix).append("out];");
            sourceLabel = labelPrefix + "out";
        }
        return sourceLabel;
    }

    static String buildVerticalVideoFilter(int sourceWidth, int sourceHeight) {
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            throw new IllegalArgumentException("invalid source video size: " + sourceWidth + "x" + sourceHeight);
        }

        int cropWidth = sourceHeight * VERTICAL_GAME_WIDTH_RATIO / VERTICAL_GAME_HEIGHT_RATIO;
        cropWidth = Math.min(sourceWidth, cropWidth);
        cropWidth -= cropWidth % 2;
        if (cropWidth <= 0) {
            throw new IllegalArgumentException("invalid vertical crop width: " + cropWidth);
        }

        int cropX = Math.max(0, (sourceWidth - cropWidth) / 2);
        cropX -= cropX % 2;
        if ((long) sourceHeight * VERTICAL_OUTPUT_WIDTH > (long) cropWidth * VERTICAL_OUTPUT_HEIGHT) {
            throw new IllegalArgumentException(
                    "source video is too narrow for vertical layout: " + sourceWidth + "x" + sourceHeight);
        }

        return String.format(Locale.ROOT,
                "crop=%d:%d:%d:0,scale=%d:-2:flags=fast_bilinear," +
                        "pad=%d:%d:0:(oh-ih)/2:color=%s",
                cropWidth, sourceHeight, cropX,
                VERTICAL_OUTPUT_WIDTH, VERTICAL_OUTPUT_WIDTH, VERTICAL_OUTPUT_HEIGHT,
                VERTICAL_BACKGROUND_COLOR);
    }
}
