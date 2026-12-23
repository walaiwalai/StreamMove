package com.sh.engine.service;

import cn.hutool.core.io.file.FileNameUtil;
import com.google.common.collect.Lists;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.media.VideoConcatCmd;
import com.sh.engine.model.ffmpeg.VideoRemuxCmd;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

/** Driver 录制分片转封装与 B 站原片合并。 */
@Component
@Slf4j
public class VideoMergeService {
    /** 将不同来源的分片先转为传输流，再合并并重编码音频。 */
    public boolean concatDiffVideos(List<String> mergedFps, File targetVideo) {
        List<File> processedFiles = Lists.newArrayList();
        File directory = targetVideo.getAbsoluteFile().getParentFile();
        try {
            for (String fp : mergedFps) {
                // 片头和正文可能来自不同目录且同名。先登记独立临时文件，失败时也清理。
                File processedFile = File.createTempFile("remux-", ".pending", directory);
                processedFiles.add(processedFile);
                if (!VideoRemuxCmd.toTransportStream(new File(fp), processedFile)) { return false; }
            }
            return VideoConcatCmd.concatWithAac(processedFiles, targetVideo);
        } catch (IOException error) {
            throw new StreamMoveException(ErrorCode.CMD_EXECUTE_ERROR, "Cannot create merge input for " + targetVideo, error);
        } finally {
            for (File file : processedFiles) {
                if (!file.delete()) { log.warn("Cannot remove intermediate media: {}", file); }
            }
        }
    }

    /** 仅在转封装成功后提交目标 MP4，失败时保留原始 TS。 */
    public boolean ts2Mp4(File fromVideo) {
        File target = new File(fromVideo.getParent(), FileNameUtil.getPrefix(fromVideo) + ".mp4");
        File pending = null;
        try {
            // 中断或超时不能留下会被下一轮当成已完成录像的 MP4。
            pending = File.createTempFile("remux-", ".pending", target.getAbsoluteFile().getParentFile());
            if (!VideoRemuxCmd.toMp4(fromVideo, pending)) { return false; }
            Files.move(pending.toPath(), target.toPath());
            return true;
        } catch (IOException error) {
            throw new StreamMoveException(ErrorCode.CMD_EXECUTE_ERROR, "Cannot save remuxed recording", error);
        } finally {
            FileUtils.deleteQuietly(pending);
        }
    }
}
