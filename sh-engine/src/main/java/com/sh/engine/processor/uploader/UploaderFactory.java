package com.sh.engine.processor.uploader;

import com.google.common.collect.Maps;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import lombok.extern.slf4j.Slf4j;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.model.storage.FileStatusModel;
import com.sh.config.utils.DateUtil;
import com.sh.config.utils.VideoFileUtil;
import com.sh.engine.constant.RecordConstant;
import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.processor.uploader.meta.BiliWorkMetaData;
import com.sh.engine.processor.uploader.meta.DouyinWorkMetaData;
import com.sh.engine.processor.uploader.meta.MeituanWorkMetaData;
import com.sh.engine.processor.uploader.meta.WechatVideoMetaData;
import com.sh.engine.processor.uploader.meta.WorkMetaData;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringSubstitutor;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.File;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * @Author : caiwen
 * @Date: 2024/9/29
 */
@Component
@Slf4j
public class UploaderFactory {
    @Resource
    private List<Uploader> uploaders;

    /**
     * 上传器
     */
    private static Map<String, Uploader> uploaderMap = Maps.newHashMap();
    private static Map<String, Semaphore> uploaderSemaphoreMap = Maps.newHashMap();

    /**
     * 存储个人信息的key
     */
    private static Map<String, String> accountKeymap = Maps.newHashMap();


    @PostConstruct
    private void init() {
        for (Uploader uploader : uploaders) {
            uploaderMap.put(uploader.getType(), uploader);
            uploaderSemaphoreMap.put(uploader.getType(), new Semaphore(uploader.getMaxUploadParallel(), true));
        }

        accountKeymap.put(UploadPlatformEnum.DOU_YIN_WEB.getType(), "douyin-cookies.json");
        accountKeymap.put(UploadPlatformEnum.WECHAT_VIDEO_WEB.getType(), "wechat-video-cookies.json");
        accountKeymap.put(UploadPlatformEnum.MEI_TUAN_VIDEO.getType(), "meituan-cookies.json");
    }

    public static Uploader getUploader(String type) {
        return uploaderMap.get(type);
    }

    public static String getAccountFileName(String type) {
        return accountKeymap.get(type);
    }

    public static Semaphore getUploaderSemaphore(String type) {
        return uploaderSemaphoreMap.get(type);
    }


    public static class BiliMetaDataBuilder implements MetaDataBuilder {
        @Override
        public WorkMetaData buildMetaData(StreamerConfig streamerConfig, String recordPath) {
            BiliWorkMetaData metaData = new BiliWorkMetaData();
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
    }

    /** 录像从原模板取标题，精彩直接传入已通过审核的标题。 */
    public static WorkMetaData recordingMetadata(String platform, StreamerConfig config, String path) {
        if (!UploadPlatformEnum.isHighlightOnly(platform)) { return null; }
        return videoMetadata(platform, genTitle(config, path), config.getDesc(), config.getTags(), config.getLocation());
    }

    /** 两种发布入口共用平台元数据映射。 */
    public static WorkMetaData videoMetadata(String platform, String title, String description, List<String> tags, String location) {
        WorkMetaData metadata;
        switch (platform) {
            case "DOU_YIN_WEB":
                DouyinWorkMetaData douyin = new DouyinWorkMetaData();
                douyin.setLocation(location);
                metadata = douyin;
                break;
            case "WECHAT_VIDEO_WEB": metadata = new WechatVideoMetaData(); break;
            case "MEI_TUAN_VIDEO": metadata = new MeituanWorkMetaData(); break;
            default: return null;
        }
        metadata.setTitle(title);
        metadata.setDesc(description);
        metadata.setTags(tags);
        return metadata;
    }

    /** BUSY 表示尚未尝试，不触发失败通知或保留期计时。 */
    public enum PublicationResult { SUCCESS, FAILED, BUSY }

    /** 单平台交付边界。许可忙时留待下一轮，平台故障不能中断其他目标。 */
    public static PublicationResult publish(String platform, UploadRequest request) {
        Uploader uploader = getUploader(platform);
        Semaphore permit = getUploaderSemaphore(platform);
        if (uploader == null || permit == null) {
            throw new StreamerRecordException(ErrorEnum.INVALID_PARAM, "Uploader unavailable: " + platform);
        }
        if (!permit.tryAcquire()) { return PublicationResult.BUSY; }
        String path = request.getRecordPath();
        try {
            FileStatusModel status = FileStatusModel.loadFromFile(path);
            if (status.isFinishPost(platform)) { return PublicationResult.SUCCESS; }
            boolean success = performUpload(uploader, request);
            FileStatusModel latest = FileStatusModel.loadFromFile(path);
            if (success) { latest.finishPost(platform); } else { latest.failPost(platform); }
            latest.writeSelfToFile(path);
            return success ? PublicationResult.SUCCESS : PublicationResult.FAILED;
        } finally {
            permit.release();
        }
    }

    /** 保留录像预处理失败可继续投稿的约定，中断立即退出本轮发布。 */
    private static boolean performUpload(Uploader uploader, UploadRequest request) {
        try {
            try { uploader.preProcess(request.getRecordPath()); }
            catch (RuntimeException error) {
                if (Thread.currentThread().isInterrupted()) { throw error; }
                log.error("Upload preprocessing failed, platform: {}", uploader.getType(), error);
            }
            if (Thread.currentThread().isInterrupted()) { throw new InterruptedException("Upload cancelled"); }
            return uploader.upload(request);
        } catch (Exception error) {
            if (error instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Publication interrupted", error);
            }
            log.error("Upload failed, platform: {}, path: {}", uploader.getType(), request.getRecordPath(), error);
            return false;
        }
    }

    /**
     * 根据标题模板生成视频标题
     *
     * @param streamerConfig 配置
     * @param recordPath     保存路径名称
     * @return 视频标题
     */
    private static String genTitle(StreamerConfig streamerConfig, String recordPath) {
        FileStatusModel fileStatusModel = FileStatusModel.loadFromFile(recordPath);

        // 检查弹幕文件（支持所有媒体格式）
        List<File> videos = VideoFileUtil.listRecordedFiles(recordPath);
        boolean hasDanmuMerged = videos.stream().anyMatch(video -> video.getName().contains(RecordConstant.DAMAKU_FILE_PREFIX));

        String timeV = new File(recordPath).getName();
        Date recordDate = DateUtil.covertStr2Date(timeV, DateUtil.YYYY_MM_DD_HH_MM_SS_V2);

        Map<String, String> paramsMap = Maps.newHashMap();
        paramsMap.put("time", DateUtil.describeTime(timeV, DateUtil.YYYY_MM_DD_HH_MM_SS_V2));
        paramsMap.put("date", DateUtil.formatTime(recordDate, DateUtil.YYYY_MM_DD));
        paramsMap.put("hour24", DateUtil.formatTime(recordDate, DateUtil.HH));
        paramsMap.put("streamTitle", StringUtils.isBlank(fileStatusModel.getStreamTitle()) ? "直播回放" : fileStatusModel.getStreamTitle());
        paramsMap.put("name", hasDanmuMerged ? streamerConfig.getName() + "-带弹幕" : streamerConfig.getName());

        if (StringUtils.isNotBlank(streamerConfig.getTemplateTitle())) {
            StringSubstitutor sub = new StringSubstitutor(paramsMap);
            return sub.replace(streamerConfig.getTemplateTitle());
        } else {
            return streamerConfig.getName() + " " + timeV + " " + "录播";
        }
    }

    interface MetaDataBuilder {
        WorkMetaData buildMetaData(StreamerConfig config, String recordPath);
    }
}
