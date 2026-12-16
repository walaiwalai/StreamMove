package com.sh.engine.processor;

import com.sh.config.configuration.DriverMode;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.manager.StatusManager;
import com.sh.config.model.config.CommonParamKey;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.config.repo.StreamerRepoService;
import com.sh.config.utils.DiskSpaceGuard;
import com.sh.config.utils.ExecutorPoolUtil;
import com.sh.engine.constant.RecordStageEnum;
import com.sh.engine.constant.RecordTaskStateEnum;
import com.sh.engine.constant.StreamChannelTypeEnum;
import com.sh.engine.event.StreamRecordEndEvent;
import com.sh.engine.event.StreamRecordStartEvent;
import com.sh.engine.manager.CacheBizManager;
import com.sh.engine.model.RecordContext;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.engine.processor.recorder.stream.StreamRecorder;
import com.sh.message.service.MsgSendService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * @Author caiwen
 * @Date 2023 12 18 23 33
 **/
@Component
@DriverMode
@Slf4j
public class StreamRecordStageProcessor extends AbstractStageProcessor {
    @Value("${sh.video-save.path}")
    private String videoSavePath;

    @Autowired
    private StatusManager statusManager;
    @Autowired
    private MsgSendService msgSendService;
    @Autowired
    private StreamerRepoService streamerRepoService;
    @Autowired
    private ConfigFetcher configFetcher;
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    @Resource
    private CacheBizManager cacheBizManager;
    @Resource
    private CommonParamCache commonParamCache;

    @Override
    public void process(RecordContext context) {
        super.process(context);
        if (context.getChannelEnum() == StreamChannelTypeEnum.FEISHU_BITABLE_MONITOR) {
            context.setState(RecordTaskStateEnum.END);
        }
    }

    @Override
    public void processInternal(RecordContext context) {
        if (context.getChannelEnum() == StreamChannelTypeEnum.FEISHU_BITABLE_MONITOR) {
            if (context.getStreamRecorder() != null) {
                context.getStreamRecorder().start(null);
            }
            return;
        }
        String name = StreamerInfoHolder.getCurStreamerName();
        StreamerConfig streamerConfig = ConfigFetcher.getStreamerInfoByName(name);
        // 是否已经结束录制
        if (context.getStreamRecorder() == null) {
            return;
        }
        String savePath = genRegPathByRegDate(context.getStreamRecorder().getRegDate(), name);

        // 录播达到最大个数限制（直播不拦截）
        int maxRecordingCount = commonParamCache.getInt(CommonParamKey.MAX_RECORDING_COUNT, 2);
        if (streamerConfig.isRecordWhenOnline()) {
            statusManager.addRoomPathStatus(savePath, name);
        } else if (!statusManager.tryAddRoomPathStatus(savePath, name, maxRecordingCount)) {
            log.info("hit max recording count or already recording, will return, name: {}.", name);
            return;
        }

        // streamrecorder.io 是下载VOD，不需要启动弹幕录制
        boolean recordLocal = context.getChannelEnum() != StreamChannelTypeEnum.STREAM_RECORDER_IO;

        try {
            // 1. 前期准备
            recordPreProcess(context.getStreamRecorder(), streamerConfig, savePath);

            // 2. 录制
            // 初始化
            context.getStreamRecorder().init(savePath);
            // 发布录制开始事件，让监听器处理弹幕录制
            if (recordLocal) {
                StreamRecordStartEvent event = new StreamRecordStartEvent(this, name, context.getStreamRecorder().getRegDate());
                eventPublisher.publishEvent(event);
            }

            // 录像(长时间)
            startWithDiskProtection(context.getStreamRecorder(), savePath);
        } catch (Exception e) {
            log.error("record error, savePath: {}", savePath, e);
            throw e;
        } finally {
            try {
                // 发布录制结束事件，让监听器处理弹幕录制停止
                if (recordLocal) {
                    StreamRecordEndEvent finishEvent = new StreamRecordEndEvent(this, name);
                    eventPublisher.publishEvent(finishEvent);
                }
            } finally {
                statusManager.deleteRoomPathStatus(name);
            }
        }
        // 3. 后置操作
        recordPostProcess(context.getStreamRecorder(), streamerConfig);
    }

    /** 复用调度池监测长录制；触及停止线则中断原录制线程，finally 取消监测。 */
    private void startWithDiskProtection(StreamRecorder recorder, String savePath) {
        Path directory = Paths.get(savePath);
        try {
            DiskSpaceGuard.start(directory, 0);
        } catch (IOException error) {
            throw new StreamerRecordException(ErrorEnum.RECORD_ERROR, "Insufficient recording disk space", error);
        }
        Thread recordingThread = Thread.currentThread();
        AtomicBoolean active = new AtomicBoolean(true);
        ScheduledFuture<?> monitor = ExecutorPoolUtil.getFlushPool()
                .scheduleWithFixedDelay(() -> {
                    synchronized (active) {
                        if (!active.get()) { return; }
                        try { DiskSpaceGuard.writing(directory); }
                        catch (IOException error) {
                            log.error("Recording disk stop reserve reached, path: {}", savePath, error);
                            recordingThread.interrupt();
                        }
                    }
                }, 5, 5, TimeUnit.SECONDS);
        try {
            recorder.start(savePath);
            if (recordingThread.isInterrupted()) {
                throw new StreamerRecordException(ErrorEnum.RECORD_ERROR, "Recording interrupted by disk protection",
                        new InterruptedException("Recording cancelled"));
            }
        } finally {
            synchronized (active) { active.set(false); }
            monitor.cancel(false);
        }
    }

    private void recordPreProcess(StreamRecorder streamRecorder, StreamerConfig streamerConfig, String recordPath) {
        // 1. 创建录像文件
        File recordFile = new File(recordPath);
        if (!recordFile.exists()) {
            recordFile.mkdirs();
        }

        // 2.写fileStatus.json
        FileStatusModel fileStatusModel = new FileStatusModel();
        fileStatusModel.setStreamTitle(streamRecorder.getExtraValue("streamTitle"));
        fileStatusModel.writeSelfToFile(recordPath);

        // 3.将录像文件加到threadLocal
        StreamerInfoHolder.addRecordPath(recordPath);

        // 4. 发送消息
        String streamerName = StreamerInfoHolder.getCurStreamerName();
        String msg = BooleanUtils.isTrue(streamerConfig.isRecordWhenOnline()) ?
                "主播" + streamerName + "开播了，即将开始录制.." + "存储位置：" + recordPath :
                "主播" + streamerName + "有新的视频上传，即将开始录制.." + "存储位置：" + recordPath;
        msgSendService.sendText(msg);
    }

    private void recordPostProcess(StreamRecorder streamRecorder, StreamerConfig streamerConfig) {
        // 刷一下临时下载的内存
        String name = streamerConfig.getName();
        if (CollectionUtils.isNotEmpty(streamerConfig.getCertainVodUrls())) {
            cacheBizManager.finishCertainVideo(name, streamRecorder.getExtraValue("finishField"));
        }

        // 更新数据库
        streamerRepoService.updateLastRecordTime(name, streamRecorder.getRegDate());

        // 重新刷一下内存
        configFetcher.refreshStreamer(name);
    }

    /**
     * 生成录像保存地址
     *
     * @param date
     * @return
     */
    private String genRegPathByRegDate(Date date, String name) {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd-HH-mm-ss");
        String timeV = dateFormat.format(date);

        File regFile = new File(new File(videoSavePath, name), timeV);
        return regFile.getAbsolutePath();
    }

    @Override
    public RecordTaskStateEnum acceptState() {
        return RecordTaskStateEnum.ROOM_CHECK_FINISH;
    }

    @Override
    public RecordStageEnum getStage() {
        return RecordStageEnum.STREAM_RECORD;
    }

    @Override
    public RecordTaskStateEnum targetState() {
        return RecordTaskStateEnum.STREAM_RECORD_FINISH;
    }
}
