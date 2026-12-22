package com.sh.engine.model.ffmpeg;

import com.sh.common.media.AbstractCmd;
import lombok.extern.slf4j.Slf4j;
import com.sh.common.exception.StreamMoveException;

/**
 * @Author caiwen
 * @Date 2024 10 25 22 57
 **/
@Slf4j
public class FfmpegRecordCmd extends AbstractCmd {
    public FfmpegRecordCmd(String command) {
        super(command);
    }

    @Override
    protected void processOutputLine(String line) {
    }

    @Override
    protected void processErrorLine(String line) {
        log.error("FFMPEG>>ERROR {}", line);
    }

    public void execute(long timeoutSeconds) {
        try {
            super.execute(timeoutSeconds);
        } catch (StreamMoveException error) {
            if (Thread.currentThread().isInterrupted()) { throw error; }
            // 直播源自然关闭可能以非零退出；既有录制流程依据产物判断是否成功。
            log.info("Recording command ended, errorCode: {}", error.getErrorCode());
        }
    }
}
