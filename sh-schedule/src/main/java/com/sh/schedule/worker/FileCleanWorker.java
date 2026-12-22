package com.sh.schedule.worker;

import cn.hutool.extra.spring.SpringUtil;
import com.google.common.collect.Lists;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.StatusManager;
import com.sh.config.model.config.CommonParamKey;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.constant.RecordingFiles;
import com.sh.common.constant.UploadPlatform;
import com.sh.common.service.WeComBotNotifier;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.filefilter.DirectoryFileFilter;
import org.apache.commons.io.filefilter.NameFileFilter;
import org.quartz.JobExecutionContext;
import org.springframework.core.env.Environment;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;


/**
 * @author caiWen
 * @date 2023/2/1 23:14
 */
@Slf4j
public class FileCleanWorker extends ProcessWorker {
    private static final String STATUS_FILE_NAME = "fileStatus.json";
    private static final int DEFAULT_KEEP_HIGHLIGHT_HOURS = 6;

    @Override
    protected void executeJob(JobExecutionContext jobExecutionContext) {
        clear();
    }

    private void clear() {
        StatusManager statusManager = SpringUtil.getBean(StatusManager.class);
        WeComBotNotifier messages = SpringUtil.getBean(WeComBotNotifier.class);
        long now = System.currentTimeMillis();
        for (File streamer : listRecordDir()) {
            Collection<File> statuses = FileUtils.listFiles(streamer, new NameFileFilter(STATUS_FILE_NAME),
                    DirectoryFileFilter.INSTANCE);
            for (File status : statuses) {
                try { cleanRecord(status, statusManager, messages, now); }
                catch (Exception error) { log.error("Failed to clean record path: {}", status.getParent(), error); }
            }
        }
    }

    /** 已完成目录直接按本地进度删除；仅未完成目录需要 Redis 中的保留参数。 */
    private void cleanRecord(File statusFile, StatusManager statusManager, WeComBotNotifier messages, long now)
            throws IOException {
        File directory = statusFile.getParentFile();
        String path = directory.getAbsolutePath();
        String streamer = directory.getParentFile().getName();
        if (statusManager.isPathOccupied(path, streamer)) { return; }
        StreamerConfig config = ConfigFetcher.getStreamerInfoByName(streamer);
        if (config == null || config.getUploadPlatforms() == null || config.getUploadPlatforms().isEmpty()) { return; }
        RecordingProgress status = RecordingProgress.loadFromFile(path);
        if (status == null) {
            log.warn("File status unavailable, retain record path: {}", path);
            return;
        }
        List<String> unfinished = findUnfinishedPlatforms(config.getUploadPlatforms(), status);
        if (unfinished.isEmpty()) {
            FileUtils.deleteDirectory(directory);
            return;
        }
        // 未尝试的目标仍需原片，扫描不能代替发布入口记录失败。
        Map<String, Long> failures = status.getFirstPostFailureTimeMap();
        if (failures == null || unfinished.stream().map(failures::get).anyMatch(time -> time == null || time <= 0)) {
            return;
        }
        long reference = status.getEarliestPostFailureTime(unfinished);
        CleanupThreshold threshold = resolveThreshold(SpringUtil.getBean(CommonParamCache.class));
        long age = Math.max(0, now - reference);
        if (age >= threshold.deleteFailedMillis) {
            warnBeforeDeletingFailedDirectory(messages, streamer, path, unfinished, threshold.deleteFailedHours);
            FileUtils.deleteDirectory(directory);
        } else if (age >= threshold.keepHighlightMillis && unfinished.stream().allMatch(UploadPlatform::isHighlightOnly)) {
            keepHighlightAndStatusOnly(directory);
        }
    }

    private static List<File> listRecordDir() {
        Environment environment = SpringUtil.getBean(Environment.class);
        String videoSavePath = environment.getProperty("sh.video-save.path");
        File dir = new File(videoSavePath);
        List<File> res = Lists.newArrayList();
        File[] files = dir.listFiles();
        if (files == null) {
            log.warn("Video save path is unavailable or empty: {}", videoSavePath);
            return res;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                res.add(file);
            }
        }
        return res;
    }

    private static List<String> findUnfinishedPlatforms(List<String> uploadPlatforms,
                                                        RecordingProgress recordingProgress) {
        List<String> unfinishedPlatforms = new ArrayList<>();
        for (String platform : uploadPlatforms) {
            if (!recordingProgress.isFinishPost(platform)) {
                unfinishedPlatforms.add(platform);
            }
        }
        return unfinishedPlatforms;
    }

    static void keepHighlightAndStatusOnly(File recordDir) throws IOException {
        File highlight = new File(recordDir, RecordingFiles.HL_VIDEO);
        if (!highlight.isFile() || highlight.length() <= 0) {
            return;
        }
        File[] children = recordDir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String name = child.getName();
            if (child.isFile() && (RecordingFiles.HL_VIDEO.equals(name)
                    || STATUS_FILE_NAME.equals(name))) {
                continue;
            }
            if (child.isDirectory() && RecordingFiles.RECORD_METADATA_DIRECTORY.equals(name)) {
                continue;
            }
            if (child.isDirectory()) {
                FileUtils.deleteDirectory(child);
            } else {
                FileUtils.forceDelete(child);
            }
        }
    }

    private static CleanupThreshold resolveThreshold(CommonParamCache commonParamCache) {
        int keepHours = positiveOrDefault(commonParamCache.getInt(
                CommonParamKey.FAILED_UPLOAD_KEEP_HIGHLIGHT_HOURS, DEFAULT_KEEP_HIGHLIGHT_HOURS),
                DEFAULT_KEEP_HIGHLIGHT_HOURS);
        int deleteHours = commonParamCache.failedUploadHours();
        if (deleteHours <= keepHours) {
            log.warn("failedUploadDeleteHours ({}) must be greater than "
                    + "failedUploadKeepHighlightHours ({}); use {} hours instead",
                    deleteHours, keepHours, keepHours + 1);
            deleteHours = keepHours + 1;
        }
        return new CleanupThreshold(keepHours, deleteHours);
    }

    private static int positiveOrDefault(int value, int defaultValue) {
        return value <= 0 ? defaultValue : value;
    }

    private static void warnBeforeDeletingFailedDirectory(WeComBotNotifier weComBotNotifier,
                                                           String streamerName,
                                                           String recordPath,
                                                           List<String> unfinishedPlatforms,
                                                           int deleteHours) {
        String message = "上传失败已超过" + deleteHours + "小时，本地录像目录将被删除。"
                + "\n主播: " + streamerName
                + "\n目录: " + recordPath
                + "\n未完成平台: " + unfinishedPlatforms;
        try {
            weComBotNotifier.sendText(message);
        } catch (Exception e) {
            // 告警服务故障不能阻止磁盘兜底清理。
            log.error("Failed to send upload-retention deletion warning, path: {}",
                    recordPath, e);
        }
    }

    private static class CleanupThreshold {
        private final int deleteFailedHours;
        private final long keepHighlightMillis;
        private final long deleteFailedMillis;

        private CleanupThreshold(int keepHighlightHours, int deleteFailedHours) {
            this.deleteFailedHours = deleteFailedHours;
            this.keepHighlightMillis = TimeUnit.HOURS.toMillis(keepHighlightHours);
            this.deleteFailedMillis = TimeUnit.HOURS.toMillis(deleteFailedHours);
        }
    }
}
