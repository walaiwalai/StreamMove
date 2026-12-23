package com.sh.common.media;

import cn.hutool.core.io.file.FileNameUtil;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import org.apache.commons.collections4.CollectionUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 按列表顺序拼接分片，保留原视频轨。 */
public final class VideoConcatCmd {
    private VideoConcatCmd() {}

    /** 同一编码参数的分片直接复制音视频轨，避免再次压缩。 */
    public static boolean concat(List<File> sources, File target) {
        return concat(sources, target, "copy");
    }

    /** 不同来源的分片统一将音频转成 AAC。 */
    public static boolean concatWithAac(List<File> sources, File target) {
        return concat(sources, target, "aac");
    }

    /** 检查全部输入后写入 ffconcat 清单，路径中的单引号按其语法转义。 */
    private static boolean concat(List<File> sources, File target, String audioCodec) {
        if (CollectionUtils.isEmpty(sources)) { return false; }
        File list = new File(target.getParent(), FileNameUtil.getPrefix(target) + "-merge.txt");
        List<String> lines = new ArrayList<>(sources.size());
        for (File source : sources) {
            if (!source.isFile() || source.length() == 0) { return false; }
            lines.add("file '" + source.getAbsolutePath().replace("'", "'\\''") + "'");
        }
        try {
            Files.write(list.toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new StreamMoveException(ErrorCode.CMD_EXECUTE_ERROR, "Cannot write media list: " + list, error);
        }
        return MediaCmd.run(MediaCmd.MERGE_TIMEOUT_SECONDS, Arrays.asList("ffmpeg", "-nostdin", "-y", "-loglevel", "error",
                "-f", "concat", "-safe", "0", "-i", list.getAbsolutePath(),
                "-c:v", "copy", "-c:a", audioCodec, target.getAbsolutePath()));
    }
}
