package com.sh.engine.processor.uploader;

import com.google.common.collect.Maps;
import com.sh.common.constant.RecordingFiles;
import com.sh.common.constant.UploadPlatform;
import com.sh.common.uploader.PublicationMetadata;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.engine.util.DateUtil;
import com.sh.engine.util.RecordingDirectory;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringSubstitutor;

import java.io.File;
import java.util.Date;
import java.util.List;
import java.util.Map;

/** Driver 按主播配置和录像目录生成原片投稿信息。 */
public final class RecordingMetadata {
    private RecordingMetadata() {
    }

    /** 组装 B 站分区、版权和原片标题。 */
    public static BiliPublicationMetadata forBili(StreamerConfig streamerConfig, String recordPath) {
        BiliPublicationMetadata metaData = new BiliPublicationMetadata();
        String title = genTitle(streamerConfig, recordPath);
        metaData.setTitle(title);
        metaData.setDesc(streamerConfig.getDesc());
        metaData.setTags(streamerConfig.getTags());
        metaData.setCover(streamerConfig.getCover());
        metaData.setTid(streamerConfig.getTid());
        metaData.setCopyright(streamerConfig.getCopyright() == null ? 1 : streamerConfig.getCopyright());
        metaData.setSource(streamerConfig.getSource());
        metaData.setDynamic(title);
        return metaData;
    }

    /** 录像从原模板取标题，精彩直接传入已通过审核的标题。 */
    public static PublicationMetadata forPlatform(String platform, StreamerConfig config, String path) {
        if (!UploadPlatform.isHighlightOnly(platform)) { return null; }
        return PublicationMetadata.forPlatform(platform, genTitle(config, path), config.getDesc(), config.getTags(), config.getLocation());
    }

    /**
     * 根据标题模板生成视频标题
     *
     * @param streamerConfig 配置
     * @param recordPath     保存路径名称
     * @return 视频标题
     */
    private static String genTitle(StreamerConfig streamerConfig, String recordPath) {
        RecordingProgress recordingProgress = RecordingProgress.loadFromFile(recordPath);

        // 检查弹幕文件（支持所有媒体格式）
        List<File> videos = RecordingDirectory.listRecordedFiles(recordPath);
        boolean hasDanmuMerged = videos.stream().anyMatch(video -> video.getName().contains(RecordingFiles.DAMAKU_FILE_PREFIX));

        String timeV = new File(recordPath).getName();
        Date recordDate = DateUtil.covertStr2Date(timeV, RecordingFiles.RECORDED_AT_FORMAT);

        Map<String, String> paramsMap = Maps.newHashMap();
        paramsMap.put("time", DateUtil.describeTime(timeV, RecordingFiles.RECORDED_AT_FORMAT));
        paramsMap.put("date", DateUtil.formatTime(recordDate, DateUtil.YYYY_MM_DD));
        paramsMap.put("hour24", DateUtil.formatTime(recordDate, DateUtil.HH));
        paramsMap.put("streamTitle", StringUtils.isBlank(recordingProgress.getStreamTitle()) ? "直播回放" : recordingProgress.getStreamTitle());
        paramsMap.put("name", hasDanmuMerged ? streamerConfig.getName() + "-带弹幕" : streamerConfig.getName());

        if (StringUtils.isNotBlank(streamerConfig.getTemplateTitle())) {
            StringSubstitutor sub = new StringSubstitutor(paramsMap);
            return sub.replace(streamerConfig.getTemplateTitle());
        } else {
            return streamerConfig.getName() + " " + timeV + " " + "录播";
        }
    }
}
