package com.sh.engine.processor.plugin;

import com.sh.common.exception.StreamMoveException;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.model.storage.RecordingProgress.VideoMetaInfo;
import com.sh.engine.util.DateUtil;
import com.sh.common.utils.VideoFileUtil;
import com.sh.engine.util.RecordingDirectory;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.common.constant.RecordingFiles;
import com.sh.common.media.VideoDurationDetectCmd;
import com.sh.common.media.VideoSizeDetectCmd;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.*;
import java.util.stream.Collectors;

@Component
@Slf4j
public class VideoMetaDetectPlugin implements VideoProcessPlugin {

    private static final int PROBE_TIMEOUT_SECONDS = 300;

    @Override
    public String getPluginName() {
        return ProcessPluginEnum.VIDEO_META_DETECT.getType();
    }

    @Override
    public boolean process(String recordPath) {
        // 历史精彩成片不参与原片探测，损坏时也不能阻塞整场录播。
        List<File> videoFiles = RecordingDirectory.listRecordedFiles(recordPath)
                .stream()
                .filter(file -> !RecordingFiles.HL_VIDEO.equals(file.getName()))
                .sorted(Comparator.comparingInt(VideoFileUtil::getVideoIndex).thenComparing(File::getName))
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(videoFiles)) {
            log.info("Video files do not exist: {}", recordPath);
            return true;
        }

        // 创建视频元信息映射
        RecordingProgress recordingProgress = RecordingProgress.loadFromFile(recordPath);
        Map<String, VideoMetaInfo> metaMap = recordingProgress.getMetaMap();
        if (metaMap == null) {
            metaMap = new HashMap<>();
        }

        // 处理每个视频文件，获取元信息
        Date baseRecordTime = DateUtil.covertStr2Date((new File(recordPath)).getName(), RecordingFiles.RECORDED_AT_FORMAT);
        long start = baseRecordTime.getTime() / 1000;
        for (File videoFile : videoFiles) {
            VideoMetaInfo info = metaMap.get(videoFile.getName());
            if (info == null) {
                info = detect(videoFile);
                if (info == null) { return false; }
                metaMap.put(videoFile.getName(), info);
            }
            info.setRecordStartTimeStamp(start);
            start += info.getDurationSecond();
            info.setRecordEndTimeStamp(start);
        }

        recordingProgress.setMetaMap(metaMap);
        recordingProgress.writeSelfToFile(recordPath);
        return true;
    }

    /** 探测失败时保留分片并推迟整场处理，中断则交由上层停止。 */
    private VideoMetaInfo detect(File file) {
        VideoDurationDetectCmd duration = new VideoDurationDetectCmd(file.getAbsolutePath());
        VideoSizeDetectCmd size = new VideoSizeDetectCmd(file.getAbsolutePath());
        try {
            duration.execute(PROBE_TIMEOUT_SECONDS);
            if (!duration.isNormalExit() || !(duration.getDurationSeconds() > 0)) { return null; }
            size.execute(PROBE_TIMEOUT_SECONDS);
            if (!size.isNormalExit()) { return null; }
        } catch (StreamMoveException error) {
            if (Thread.currentThread().isInterrupted()) { throw error; }
            log.warn("Media probe failed, retaining recording: {}", file, error);
            return null;
        }
        VideoMetaInfo info = new VideoMetaInfo();
        info.setDurationSecond((int) duration.getDurationSeconds());
        info.setHeight(size.getHeight());
        info.setWidth(size.getWidth());
        log.info("Detected media: {}, duration={}s, resolution={}x{}",
                file, info.getDurationSecond(), info.getWidth(), info.getHeight());
        return info;
    }

    @Override
    public int getMaxProcessParallel() {
        return 2;
    }
}