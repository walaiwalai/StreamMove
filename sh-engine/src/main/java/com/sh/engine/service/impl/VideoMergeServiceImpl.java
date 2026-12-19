package com.sh.engine.service.impl;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.file.FileNameUtil;
import com.google.common.collect.Lists;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.utils.PictureFileUtil;
import com.sh.engine.model.ffmpeg.MediaCmd;
import com.sh.engine.model.ffmpeg.VideoSizeDetectCmd;
import com.sh.engine.model.highlight.VideoInterval;
import com.sh.engine.model.highlight.core.HighlightMask;
import com.sh.engine.model.highlight.core.HighlightMaskPlan;
import com.sh.engine.service.VideoMergeService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;


/***
 * https://trac.ffmpeg.org/wiki/Concatenate#demuxer
 * todo 代做事项
 * 2. 背景音乐
 * 3. 视频开场和结尾加上动画
 */
@Component
@Slf4j
public class VideoMergeServiceImpl implements VideoMergeService {
    private static final long REMUX_TIMEOUT_SECONDS = 2 * 3600L;
    private static final long MERGE_TIMEOUT_SECONDS = 3 * 3600L;
    private static final int COVER_DELAY_MILLIS = COVER_SECONDS * 1000;
    private static final int VERTICAL_OUTPUT_WIDTH = 1080;
    private static final int VERTICAL_OUTPUT_HEIGHT = 1920;
    private static final int VERTICAL_GAME_WIDTH_RATIO = 8;
    private static final int VERTICAL_GAME_HEIGHT_RATIO = 9;
    private static final String VERTICAL_BACKGROUND_COLOR = "0x101218";
    private static final int MAX_BLUR_RADIUS = 20;
    private static final double MASK_DARKEN_OPACITY = 0.18;

    @Override
    public boolean concatWithSameVideo(List<String> mergedFps, File targetVideo) {
        return concat(mergedFps, targetVideo, "copy");
    }

    @Override
    public boolean concatDiffVideos(List<String> mergedFps, File targetVideo) {
        List<String> processFps = Lists.newArrayList();
        try {
            for (String fp : mergedFps) {
                File processedFile = genProcessVideo(fp, targetVideo);
                if (processedFile == null) { return false; }
                processFps.add(processedFile.getAbsolutePath());
            }
            return concat(processFps, targetVideo, "aac");
        } finally {
            for (String fp : processFps) {
                if (!FileUtil.del(fp)) { log.warn("Cannot remove intermediate media: {}", fp); }
            }
        }
    }

    @Override
    public boolean mergeWithCover(List<VideoInterval> intervals, File targetVideo, String title) {
        return mergeWithCover(
                intervals, targetVideo, title, false, HighlightMaskPlan.empty());
    }

    @Override
    public boolean mergeHighlightWithCover(List<VideoInterval> intervals,
                                           File targetVideo,
                                           String title,
                                           HighlightMaskPlan maskPlan) {
        return mergeWithCover(intervals, targetVideo, title, false, maskPlan);
    }

    @Override
    public boolean mergeVerticalWithCover(List<VideoInterval> intervals, File targetVideo, String title) {
        return mergeWithCover(
                intervals, targetVideo, title, true, HighlightMaskPlan.empty());
    }

    @Override
    public boolean mergeVerticalHighlightWithCover(List<VideoInterval> intervals,
                                                   File targetVideo,
                                                   String title,
                                                   HighlightMaskPlan maskPlan) {
        return mergeWithCover(intervals, targetVideo, title, true, maskPlan);
    }

    /**
     * 统一执行横版或竖版高光合成，蒙层始终在版式变换之前作用于源画面。
     */
    private boolean mergeWithCover(List<VideoInterval> intervals,
                                   File targetVideo,
                                   String title,
                                   boolean verticalLayout,
                                   HighlightMaskPlan maskPlan) {
        if (!validateHighlightIntervals(intervals, targetVideo)) {
            return false;
        }
        File tmpSaveDir = new File(targetVideo.getParent(), "tmp-h");
        if (!tmpSaveDir.isDirectory() && !tmpSaveDir.mkdirs()) {
            throw new StreamerRecordException(
                    ErrorEnum.HIGHLIGHT_ANALYSIS_ERROR,
                    "cannot create highlight merge directory: " + tmpSaveDir.getAbsolutePath());
        }
        File thumbnailFile = new File(tmpSaveDir, "h-thumbnail.png");
        VideoSizeDetectCmd detectCmd = new VideoSizeDetectCmd(intervals.get(0).getFromVideo().getAbsolutePath());
        detectCmd.execute(50);
        int width = detectCmd.getWidth();
        int height = detectCmd.getHeight();
        int outputWidth = verticalLayout ? VERTICAL_OUTPUT_WIDTH : width;
        int outputHeight = verticalLayout ? VERTICAL_OUTPUT_HEIGHT : height;
        int fontSize = Math.max(outputHeight / 13, 20);
        if (verticalLayout) {
            int cropWidth = Math.min(width, height * VERTICAL_GAME_WIDTH_RATIO / VERTICAL_GAME_HEIGHT_RATIO);
            int contentHeight = height * outputWidth / cropWidth;
            PictureFileUtil.createHeaderCaption(title, outputWidth, outputHeight, (outputHeight - contentHeight) / 2, thumbnailFile);
        } else {
            PictureFileUtil.createTextWithVeil(title, outputWidth, outputHeight, fontSize, thumbnailFile);
        }

        String verticalVideoFilter = verticalLayout ? buildVerticalVideoFilter(width, height) : null;
        List<String> command = buildHighlightInputCommand(intervals, thumbnailFile);
        String filter = buildHighlightFilter(intervals, maskPlan, width, height, verticalVideoFilter);
        Collections.addAll(command, "-filter_complex", filter, "-map", "[v_out]", "-map", "[a_out]", "-fps_mode", "vfr",
                "-c:v", "libx264", "-preset", "superfast", "-crf", "23", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-movflags", "+faststart", targetVideo.getAbsolutePath());
        return executeHighlightMerge(command, thumbnailFile, tmpSaveDir);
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
            processCmd.execute(MERGE_TIMEOUT_SECONDS);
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

    @Override
    public boolean ts2Mp4(File fromVideo) {
        File target = new File(fromVideo.getParent(), FileNameUtil.getPrefix(fromVideo) + ".mp4");
        File pending = null;
        try {
            // 中断或超时不能留下会被下一轮当成已完成录像的 MP4。
            pending = File.createTempFile("remux-", ".pending", target.getAbsoluteFile().getParentFile());
            MediaCmd command = new MediaCmd(Arrays.asList("ffmpeg", "-nostdin", "-y", "-v", "error",
                    "-threads", "2", "-i", fromVideo.getAbsolutePath(), "-c", "copy", "-movflags", "faststart",
                    "-f", "mp4", pending.getAbsolutePath()));
            command.execute(REMUX_TIMEOUT_SECONDS);
            if (!command.isNormalExit() || pending.length() == 0) { return false; }
            Files.move(pending.toPath(), target.toPath());
            return true;
        } catch (IOException error) {
            throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_ERROR, "Cannot save remuxed recording", error);
        } finally {
            FileUtils.deleteQuietly(pending);
        }
    }

    /** 同一拼接流程按来源选择音频复制或编码，媒体路径按 ffconcat 语法转义。 */
    private boolean concat(List<String> sources, File target, String audioCodec) {
        if (CollectionUtils.isEmpty(sources)) { return false; }
        File list = new File(target.getParent(), FileNameUtil.getPrefix(target) + "-merge.txt");
        List<String> lines = Lists.newArrayList();
        for (String path : sources) {
            File source = new File(path);
            if (!source.isFile() || source.length() == 0) { return false; }
            lines.add("file '" + source.getAbsolutePath().replace("'", "'\\''") + "'");
        }
        try {
            Files.write(list.toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_ERROR, "Cannot write media list: " + list, error);
        }
        MediaCmd cmd = new MediaCmd(Arrays.asList("ffmpeg", "-nostdin", "-y", "-loglevel", "error",
                "-f", "concat", "-safe", "0", "-i", list.getAbsolutePath(),
                "-c:v", "copy", "-c:a", audioCodec, target.getAbsolutePath()));
        cmd.execute(MERGE_TIMEOUT_SECONDS);
        return cmd.isNormalExit();
    }

    private File genProcessVideo(String filePath, File targetVideo) {
        File originalFile = new File(filePath);
        String processFileName = FileNameUtil.getPrefix(originalFile) + "-processd." + FileNameUtil.getSuffix(originalFile);
        File processedFile = new File(targetVideo.getParent(), processFileName);

        MediaCmd processCmd = new MediaCmd(Arrays.asList("ffmpeg", "-nostdin", "-y", "-loglevel", "error",
                "-i", filePath, "-c", "copy", "-bsf:v", "h264_mp4toannexb", "-f", "mpegts", processedFile.getAbsolutePath()));
        processCmd.execute(MERGE_TIMEOUT_SECONDS);
        return processCmd.isNormalExit() ? processedFile : null;
    }

    public static void main(String[] args) {
        VideoMergeServiceImpl videoMergeService = new VideoMergeServiceImpl();
        File targetFile = new File("G:\\stream_record\\download\\mytest-mac\\2025-08-15-20-59-48\\tmp-h\\final-test.mp4");

        List<VideoInterval> intervals = Lists.newArrayList(
                new VideoInterval(new File("G:\\stream_record\\download\\mytest-mac\\2025-08-15-20-59-48\\seg-04.mp4"), 10.0, 20.0),
                new VideoInterval(new File("G:\\stream_record\\download\\mytest-mac\\2025-08-15-20-59-48\\seg-04.mp4"), 20.0, 40.0)
        );
        videoMergeService.mergeWithCover(intervals, targetFile, "Thesy精彩直播\n2929-98-1晚上");
    }
}

