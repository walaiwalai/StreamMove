package com.sh.engine.processor;

import com.sh.config.configuration.DriverMode;
import cn.hutool.core.io.FileUtil;
import com.alibaba.fastjson.JSONException;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.StatusManager;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.config.utils.VideoFileUtil;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.engine.constant.RecordConstant;
import com.sh.engine.constant.RecordStageEnum;
import com.sh.engine.constant.RecordTaskStateEnum;
import com.sh.engine.model.RecordContext;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.engine.processor.plugin.VideoProcessPlugin;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.File;
import java.util.Collections;
import java.util.Comparator;
import java.util.Map;
import java.util.List;
import java.util.HashMap;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

/**
 * @Author caiwen
 * @Date 2024 01 26 21 45
 * 视频的预处理工序
 * 按插件顺序完成录像处理，交付本轮可上传媒体。
 **/
@Component
@DriverMode
@Slf4j
public class WorkProcessStageProcessor extends AbstractStageProcessor {
    @Resource
    private List<VideoProcessPlugin> videoProcessPlugins;

    @Resource
    private StatusManager statusManager;

    private final Map<String, VideoProcessPlugin> plugins = new HashMap<>();
    private final Map<String, Semaphore> pluginSemaphoreMap = new HashMap<>();

    @PostConstruct
    private void init() {
        for (VideoProcessPlugin plugin : videoProcessPlugins) {
            plugins.put(plugin.getPluginName(), plugin);
            pluginSemaphoreMap.put(plugin.getPluginName(), new Semaphore(plugin.getMaxProcessParallel(), true));
        }
    }

    @Override
    public void processInternal(RecordContext context) {
        context.getProcessedRecordFiles().clear();
        StreamerConfig config = ConfigFetcher.getStreamerInfoByName(StreamerInfoHolder.getCurStreamerName());
        StreamerRecordException deferred = null;
        for (String path : StreamerInfoHolder.getCurRecordPaths()) {
            try {
                List<File> files = processRecording(path, config);
                if (!files.isEmpty()) { context.getProcessedRecordFiles().put(path, files); }
            } catch (StreamerRecordException error) {
                if (error.getErrorEnum() != ErrorEnum.PROCESS_LATER || Thread.currentThread().isInterrupted()) { throw error; }
                log.warn("Processing deferred for recording: {}", path, error);
                deferred = error;
            }
        }
        if (deferred != null && context.getProcessedRecordFiles().isEmpty()) { throw deferred; }
    }

    /** 插件执行完后统一发现目录媒体；历史成片仅在旧弹幕剪辑启用且完成时交付。 */
    private List<File> processRecording(String path, StreamerConfig config) {
        if (!FileUtil.exist(path) || statusManager.isPathOccupied(path, StreamerInfoHolder.getCurStreamerName())) {
            return Collections.emptyList();
        }
        FileStatusModel status;
        try {
            status = FileStatusModel.loadFromFile(path);
        } catch (JSONException error) {
            // 仅隔离进度损坏的目录，不重置已投稿记录，也不输出可能含业务数据的 JSON。
            log.warn("Invalid file status, retaining recording: {}", path);
            return Collections.emptyList();
        }
        if (status == null || status.getFinishedPlugins() == null || status.getFinishedPlatforms() == null
                || status.getUploadInfo() == null) {
            log.warn("File status unavailable, path: {}", path);
            return Collections.emptyList();
        }
        List<String> configuredPlugins = ProcessPluginEnum.getAllPlugins(config);
        for (String name : configuredPlugins) {
            if (status.isFinishedPlugin(name) || !plugins.containsKey(name)) { continue; }
            status = runPlugin(path, ProcessPluginEnum.of(name), status);
        }
        boolean includeLegacyHighlight = configuredPlugins.contains(ProcessPluginEnum.DAN_MU_HL_VOD_CUT.getType())
                && status.isFinishedPlugin(ProcessPluginEnum.DAN_MU_HL_VOD_CUT.getType());
        List<File> files = VideoFileUtil.listRecordedFiles(path).stream()
                .filter(file -> includeLegacyHighlight || !RecordConstant.HL_VIDEO.equals(file.getName()))
                .sorted(Comparator.comparingInt(VideoFileUtil::getVideoIndex).thenComparing(File::getName))
                .collect(Collectors.toList());
        // 投稿完成按目录记录，不能跳过损坏的分片后把整场标为成功。
        for (File file : files) {
            if (!file.isFile() || file.length() == 0) {
                log.warn("Retaining recording with unavailable media: {}", file);
                return Collections.emptyList();
            }
        }
        return files;
    }

    /** 许可和目录占用在各自 finally 释放；未获得许可不能释放。 */
    private FileStatusModel runPlugin(String path, ProcessPluginEnum type, FileStatusModel status) {
        String name = type.getType();
        if (!statusManager.tryStartPostProcess(path, name)) {
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER);
        }
        try {
            Semaphore permit = pluginSemaphoreMap.get(name);
            if (!permit.tryAcquire()) { throw new StreamerRecordException(ErrorEnum.PROCESS_LATER); }
            try { return executePlugin(path, type, status); }
            finally { permit.release(); }
        } finally {
            statusManager.finishPostProcess(path);
        }
    }

    /** 系统插件和未完成处理阻止交付；普通可选插件保留原异常继续策略。 */
    private FileStatusModel executePlugin(String path, ProcessPluginEnum type, FileStatusModel previous) {
        VideoProcessPlugin plugin = plugins.get(type.getType());
        try {
            if (!plugin.process(path)) { throw new StreamerRecordException(ErrorEnum.PROCESS_LATER); }
        } catch (RuntimeException error) {
            if (type.isSystem() || (error instanceof StreamerRecordException
                    && ((StreamerRecordException) error).getErrorEnum() == ErrorEnum.PROCESS_LATER)) {
                throw error;
            }
            log.error("Optional plugin processing failed, plugin: {}, path: {}", type.getType(), path, error);
            return previous;
        }
        // 完成记录属于处理阶段；落盘失败不能按可选插件失败吞掉并继续上传。
        FileStatusModel status = FileStatusModel.loadFromFile(path);
        if (status == null) { throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Processing state unavailable: " + path); }
        status.finishPlugin(type.getType());
        status.writeSelfToFile(path);
        log.info("Plugin processing succeeded, plugin: {}, path: {}", type.getType(), path);
        return status;
    }

    @Override
    public RecordTaskStateEnum acceptState() {
        return RecordTaskStateEnum.STREAM_RECORD_FINISH;
    }

    @Override
    public RecordStageEnum getStage() {
        return RecordStageEnum.VIDEO_PROCESS;
    }

    @Override
    public RecordTaskStateEnum targetState() {
        return RecordTaskStateEnum.VIDEO_PROCESS_FINISH;
    }
}
