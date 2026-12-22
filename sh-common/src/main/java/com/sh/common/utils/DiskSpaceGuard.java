package com.sh.common.utils;

import java.io.IOException;
import java.nio.file.*;

/** 录制、候选传输和编码共用磁盘启动余量与写入停止线。 */
public final class DiskSpaceGuard {
    private static final long START_RESERVE_BYTES = 20L * 1024 * 1024 * 1024;
    private static final long STOP_RESERVE_BYTES = 5L * 1024 * 1024 * 1024;
    private DiskSpaceGuard() { }

    /** 输入和输出的峰值预算由调用方提供；不足时拒绝新的写入。 */
    public static void start(Path directory, long expectedBytes) throws IOException {
        if (expectedBytes < 0) { throw new IllegalArgumentException("Invalid disk reserve budget"); }
        Files.createDirectories(directory);
        if (Files.getFileStore(directory).getUsableSpace() - expectedBytes < START_RESERVE_BYTES) {
            throw new IOException("Insufficient disk space before starting media work");
        }
    }

    /** 长写入使用较低停止线，磁盘变化不能被当作正常处理结束。 */
    public static void writing(Path directory) throws IOException {
        if (Files.getFileStore(directory).getUsableSpace() < STOP_RESERVE_BYTES) { throw new IOException("Disk stop reserve reached"); }
    }
}
