package com.sh.engine.constant;

import com.sh.common.delivery.HighlightGame;
import com.sh.common.delivery.RecordingJob;

import com.google.common.collect.Lists;
import com.sh.config.model.config.StreamerConfig;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * @Author : caiwen
 * @Date: 2024/9/30
 */
public enum ProcessPluginEnum {
    TS_2_MP4_TRANSFER("TS_2_MP4_TRANSFER", "ts文件转成MP4", true, 4),
    VIDEO_META_DETECT("VIDEO_META_DETECT", "视频元数据检测", true, 5),
    DAMAKU_MERGE(RecordingJob.DANMAKU_PLUGIN, "弹幕合成", false, 6),
    /**
     * type 保留旧值以兼容已有主播配置，当前只对应通用框架实现。
     */
    LOL_HL_VOD_CUT(HighlightGame.LOL.getPlugin(), "英雄联盟高光剪辑", false, 9),
    VALORANT_HL_VOD_CUT(HighlightGame.VALORANT.getPlugin(), "无畏契约高光剪辑", false, 10),

    DELTA_HL_VOD_CUT(HighlightGame.DELTA.getPlugin(), "三角洲行动高光剪辑", false, 11),

    THUMBNAIL_GEN("THUMBNAIL_GEN", "视频封面生成", false, 15),
    ;

    final String type;
    final String desc;
    final boolean system;

    /**
     * 越小越先处理
     */
    final int order;

    ProcessPluginEnum(String type, String desc, boolean system, int order) {
        this.type = type;
        this.desc = desc;
        this.system = system;
        this.order = order;
    }

    public String getType() {
        return type;
    }

    public boolean isSystem() {
        return system;
    }

    public int getOrder() {
        return order;
    }


    public static ProcessPluginEnum of(String type) {
        for (ProcessPluginEnum value : ProcessPluginEnum.values()) {
            if (Objects.equals(value.getType(), type)) {
                return value;
            }
        }
        return null;
    }

    public static List<String> getAllPlugins(StreamerConfig streamerConfig) {
        if (BooleanUtils.isTrue(streamerConfig.isOnlyAudio())) {
            return Lists.newArrayList();
        }

        List<ProcessPluginEnum> allPlugins = Arrays.stream(ProcessPluginEnum.values())
                .filter(ProcessPluginEnum::isSystem)
                .collect(Collectors.toList());

        List<String> plugins = streamerConfig.getVideoPlugins();
        if (CollectionUtils.isNotEmpty(plugins)) {
            for (String plugin : plugins) {
                ProcessPluginEnum pluginEnum = ProcessPluginEnum.of(plugin);
                if (pluginEnum == null) {
                    continue;
                }
                allPlugins.add(pluginEnum);
            }
        }

        // 同一场只交付一次。配置精彩剪辑时，整场录像任务同时携带弹幕合成要求。
        if (Arrays.stream(HighlightGame.values()).anyMatch(game -> plugins != null && plugins.contains(game.getPlugin()))) {
            allPlugins.removeIf(plugin -> plugin == DAMAKU_MERGE);
        }

        // 按照order排序
        return allPlugins.stream()
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingInt(ProcessPluginEnum::getOrder))
                .map(ProcessPluginEnum::getType)
                .collect(Collectors.toList());
    }
}
