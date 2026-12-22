package com.sh.engine.processor.uploader;

import com.sh.common.uploader.UploadRequest;
import com.sh.common.uploader.Uploader;
import cn.hutool.core.io.FileUtil;
import com.google.common.collect.Lists;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.model.config.CommonParamKey;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.engine.util.RecordingDirectory;
import com.sh.common.constant.RecordingFiles;
import com.sh.common.constant.UploadPlatform;
import com.sh.engine.model.StreamerInfoHolder;
import com.sh.engine.model.bili.BiliWebWorkPostCommand;
import com.sh.engine.model.bili.BiliWebSeasonCommand;
import com.sh.engine.model.bili.BiliWebVideoUploadCommand;
import com.sh.common.uploader.UploadedVideo;
import com.sh.engine.service.VideoMergeService;
import com.sh.common.service.WeComBotNotifier;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * @Author caiwen
 * @Date 2024 01 05 21 27
 **/
@Slf4j
@Component
public class BiliWebUploader extends Uploader {
    @Resource
    private WeComBotNotifier weComBotNotifier;
    @Resource
    private VideoMergeService videoMergeService;
    @Resource
    private BiliWebSeasonCommand biliWebSeasonCommand;
    @Resource
    private CommonParamCache commonParamCache;

    @Override
    public String getType() {
        return UploadPlatform.BILI_WEB.getType();
    }

    @Override
    public void initUploader() {

    }

    @Override
    public boolean upload(UploadRequest request) throws Exception {
        String recordPath = request.getRecordPath();
        // 0. 获取要上传的文件
        List<File> localVideos = fetchUploadVideos(request);
        if (CollectionUtils.isEmpty(localVideos)) {
            return true;
        }
        String cookies = resolveBiliCookies(ConfigFetcher.getStreamerInfoByName(StreamerInfoHolder.getCurStreamerName()));
        String uid = uploadUid(cookies);
        RecordingProgress progress = RecordingProgress.loadFromFile(recordPath);
        if (progress.getBiliWebUploadUid() != null && !progress.getBiliWebUploadUid().equals(uid)) {
            throw new StreamMoveException(ErrorCode.POST_WORK_ERROR, "Bilibili upload account changed");
        }

        // 1. 上传视频
        List<UploadedVideo> remoteVideos = Lists.newArrayList();
        for (int i = 0; i < localVideos.size(); i++) {
            File localVideo = localVideos.get(i);
            UploadedVideo uploadedVideo = getUploadedVideo(recordPath, localVideo);
            if (uploadedVideo != null) {
                log.info("video has been uploaded, will skip, path: {}", localVideo.getAbsolutePath());
                remoteVideos.add(uploadedVideo);
                continue;
            }

            // 1.1 上传单个视频
            BiliWebVideoUploadCommand command = new BiliWebVideoUploadCommand(localVideo, cookies);
            uploadedVideo = command.upload();

            if (uploadedVideo == null) {
                // 上传失败，发送作品为空均视为失败
                weComBotNotifier.sendText(localVideo.getAbsolutePath() + "路径下的视频上传B站失败！");
                throw new StreamMoveException(ErrorCode.UPLOAD_CHUNK_ERROR);
            }

            progress.setBiliWebUploadUid(uid);
            progress.finishUpload(getType(), localVideo.getName(), uploadedVideo.getServerFileName(), localVideo.length());
            progress.writeSelfToFile(recordPath);
            remoteVideos.add(uploadedVideo);

            // 1.2 发消息
            weComBotNotifier.sendText(localVideo.getAbsolutePath() + "路径下的视频上传B站成功！");
        }

        // 2. 提交作品
        Long aid = Optional.ofNullable(progress.getBiliWebPostedAid()).orElseGet(() -> {
            Long postedAid = new BiliWebWorkPostCommand(remoteVideos, recordPath, cookies).postWork();
            if (postedAid == null) {
                throw new StreamMoveException(ErrorCode.POST_WORK_ERROR);
            }
            progress.setBiliWebPostedAid(postedAid);
            progress.writeSelfToFile(recordPath);
            return postedAid;
        });

        // 3. 作品加入合集（没有合集就创建）
        biliWebSeasonCommand.addWorkToStreamerSeason(aid, cookies);

        return true;
    }

    /** 交付与投稿按相同顺序选择账号，配置了主播专属登录时不回退通用账号。 */
    public String resolveBiliCookies(StreamerConfig config) {
        String cookies = StringUtils.isNotBlank(config.getCertainBiliCookies())
                ? config.getCertainBiliCookies() : commonParamCache.get(CommonParamKey.BILI_COOKIES);
        if (StringUtils.isBlank(cookies)) {
            throw new StreamMoveException(ErrorCode.PRE_UPLOAD_ERROR, "Missing Bilibili login");
        }
        return cookies;
    }

    /** 提取账号 ID。无法确认 UID 时只保留原有独立投稿能力，不能共享上传记录。 */
    public static String uploadUid(String cookies) {
        String uid = null;
        for (String field : cookies.split(";")) {
            String value = field.trim();
            if (!value.startsWith("DedeUserID=")) { continue; }
            if (uid != null) { return null; }
            uid = StringUtils.substringAfter(value, "=");
        }
        return uid != null && uid.matches("[1-9][0-9]*") ? uid : null;
    }

    @Override
    public void preProcess(String recordPath) {
        // 特殊逻辑： 如果带有b站片头视频，再合成一份新的视频
        String streamerName = StreamerInfoHolder.getCurStreamerName();
        StreamerConfig streamerConfig = ConfigFetcher.getStreamerInfoByName(streamerName);
        List<String> biliOpeningAnimations = streamerConfig.getBiliOpeningAnimations();
        File highlightTmpDir = new File(recordPath, "tmp-h");
        if (CollectionUtils.isEmpty(biliOpeningAnimations) || !highlightTmpDir.exists()) {
            return;
        }

        // 目标合成视频
        File exclusiveDir = new File(recordPath, getType());
        if (!exclusiveDir.exists()) {
            exclusiveDir.mkdirs();
        }

        File targetFile = new File(exclusiveDir, RecordingFiles.HL_VIDEO);
        if (targetFile.exists()) {
            return;
        }

        // 根据streamerName的hash随机取BiliOpeningAnimations的片头
        int index = Math.abs(recordPath.hashCode() % biliOpeningAnimations.size());
        String biliOpeningAnimation = biliOpeningAnimations.get(index);
        List<String> localFps = RecordingDirectory.listRecordedFiles(highlightTmpDir.getAbsolutePath())
                .stream()
                .sorted(Comparator.comparingLong(File::lastModified))
                .map(File::getAbsolutePath)
                .collect(Collectors.toList());
        int insertIndex = 0;
        localFps.add(insertIndex, biliOpeningAnimation);


        // 合并视频片头
        boolean success = videoMergeService.concatDiffVideos(localFps, targetFile);
        String msgPrefix = success ? "合并视频片头完成！路径为：" : "合并视频片头失败！路径为：";
        weComBotNotifier.sendText(msgPrefix + targetFile.getAbsolutePath());
    }

    /**
     * 获取要上传的视频
     *
     * @param request 处理阶段交付的有序媒体
     * @return 要上传的视频
     */
    private List<File> fetchUploadVideos(UploadRequest request) {
        String recordPath = request.getRecordPath();
        long videoPartLimitSize = commonParamCache.getInt(CommonParamKey.VIDEO_PART_LIMIT_SIZE, 0) * 1024L * 1024L;

        // 只将精彩成片置顶，转码或重写分片不会改变处理阶段的顺序。
        List<File> allVideos = request.getVideos()
                .stream()
                .filter(file -> FileUtil.size(file) >= videoPartLimitSize)
                .sorted(Comparator.comparing(file -> !RecordingFiles.HL_VIDEO.equals(file.getName())))
                .collect(Collectors.toList());


        // 专属文件夹(优先替换)
        File exclusiveDir = new File(recordPath, getType());
        Collection<File> exclusiveFiles;
        if (exclusiveDir.exists()) {
            exclusiveFiles = RecordingDirectory.listRecordedFiles(exclusiveDir.getAbsolutePath());
        } else {
            exclusiveFiles = Collections.emptyList();
        }
        Map<String, File> exclusiveFileMap = exclusiveFiles.stream().collect(Collectors.toMap(File::getName, Function.identity(), (v1, v2) -> v2));
        List<File> res = Lists.newArrayList();
        for (File video : allVideos) {
            File addVideo = exclusiveFileMap.getOrDefault(video.getName(), video);
            res.add(addVideo);
            log.info("Final added video: {}", addVideo.getAbsolutePath());
        }
        return res;
    }
}
