package com.sh.common.utils;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author caiWen
 * @date 2023/2/16 23:28
 */
public class VideoFileUtil {
    private static final Pattern VIDEO_SEGMENT_PATTERN = Pattern.compile(
            "(?:^|[^a-zA-Z0-9])P(\\d{1,9})(?=$|[^0-9])",
            Pattern.CASE_INSENSITIVE);

    /**
     * 提取文件名中的 P 分片编号；非分片视频排在分片视频之后，由调用方继续按路径排序。
     *
     * <p>编号不要求占满整个主文件名，因此同时支持 {@code P02.mp4} 和
     * {@code 2-P02-1080P.mp4}。</p>
     */
    public static Integer getVideoIndex(File videoFile) {
        Matcher matcher = VIDEO_SEGMENT_PATTERN.matcher(videoFile.getName());
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : Integer.MAX_VALUE;
    }

    public static byte[] fetchBlock(File targetFile, long start, int blockSize) throws IOException {
        byte[] b = new byte[blockSize];
        try (RandomAccessFile raf = new RandomAccessFile(targetFile, "r")) {
            raf.seek(start);
            raf.read(b, 0, blockSize);
        }
        return b;
    }
}
