package com.sh.engine.model;

import com.sh.engine.constant.RecordTaskStateEnum;
import com.sh.engine.constant.StreamChannelTypeEnum;
import com.sh.engine.processor.recorder.danmu.DanmakuRecorder;
import com.sh.engine.processor.recorder.stream.StreamRecorder;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * @Author caiwen
 * @Date 2023 12 18 23 03
 **/
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class RecordContext {
    /** 本轮处理阶段交付的媒体，失败或无媒体目录不进入上传。 */
    @Builder.Default
    private Map<String, List<File>> processedRecordFiles = new LinkedHashMap<>();

    /**
     * 渠道
     */
    private StreamChannelTypeEnum channelEnum;

    /**
     * 当前状态
     */
    private RecordTaskStateEnum state;

    /**
     * 对应的录像机
     */
    private StreamRecorder streamRecorder;
}
