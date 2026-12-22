package com.sh.engine.service;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.file.FileNameUtil;
import com.google.common.collect.Lists;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.media.MediaCmd;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/** Driver 录制分片转封装与 B 站原片合并。 */
@Component
@Slf4j
public class VideoMergeService {
    private static final long REMUX_TIMEOUT_SECONDS = 2 * 3600L;

    /** 将不同来源的分片先转为传输流，再合并并重编码音频。 */
    public boolean concatDiffVideos(List<String> mergedFps, File targetVideo) {
        List<String> processFps = Lists.newArrayList();
        try {
            for (String fp : mergedFps) {
                File processedFile = genProcessVideo(fp, targetVideo);
                if (processedFile == null) { return false; }
                processFps.add(processedFile.getAbsolutePath());
            }
            return MediaCmd.concat(processFps, targetVideo, "aac");
        } finally {
            for (String fp : processFps) {
                if (!FileUtil.del(fp)) { log.warn("Cannot remove intermediate media: {}", fp); }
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
            MediaCmd command = new MediaCmd(Arrays.asList("ffmpeg", "-nostdin", "-y", "-v", "error",
                    "-threads", "2", "-i", fromVideo.getAbsolutePath(), "-c", "copy", "-movflags", "faststart",
                    "-f", "mp4", pending.getAbsolutePath()));
            command.execute(REMUX_TIMEOUT_SECONDS);
            if (!command.isNormalExit() || pending.length() == 0) { return false; }
            Files.move(pending.toPath(), target.toPath());
            return true;
        } catch (IOException error) {
            throw new StreamMoveException(ErrorCode.CMD_EXECUTE_ERROR, "Cannot save remuxed recording", error);
        } finally {
            FileUtils.deleteQuietly(pending);
        }
    }

    private File genProcessVideo(String filePath, File targetVideo) {
        File originalFile = new File(filePath);
        String processFileName = FileNameUtil.getPrefix(originalFile) + "-processd." + FileNameUtil.getSuffix(originalFile);
        File processedFile = new File(targetVideo.getParent(), processFileName);

        MediaCmd processCmd = new MediaCmd(Arrays.asList("ffmpeg", "-nostdin", "-y", "-loglevel", "error",
                "-i", filePath, "-c", "copy", "-bsf:v", "h264_mp4toannexb", "-f", "mpegts", processedFile.getAbsolutePath()));
        processCmd.execute(MediaCmd.MERGE_TIMEOUT_SECONDS);
        return processCmd.isNormalExit() ? processedFile : null;
    }
}
