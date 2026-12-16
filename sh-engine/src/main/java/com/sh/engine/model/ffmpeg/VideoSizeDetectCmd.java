package com.sh.engine.model.ffmpeg;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import java.util.Arrays;

/**
 * 视频大小检查命令
 *
 * @Author caiwen
 * @Date 2024 10 26 10 52
 **/
@Slf4j
public class VideoSizeDetectCmd extends AbstractCmd {
    private final StringBuilder output = new StringBuilder();

    private int width;
    private int height;

    public VideoSizeDetectCmd(String filePath) {
        super(Arrays.asList("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
                "stream=width,height", "-of", "csv=p=0", filePath), null);
    }

    @Override
    protected void processOutputLine(String line) {
        output.append(line).append("\n");
    }

    @Override
    protected void processErrorLine(String line) {

    }

    public void execute(long timeoutSeconds) {
        super.execute(timeoutSeconds);

        // 执行完成后
        String outputStr = StringUtils.trim(output.toString());
        if (StringUtils.isEmpty(outputStr)) {
            // 没有视频流（纯音频录制），设置宽高为0
            width = 0;
            height = 0;
            return;
        }
        String[] split = outputStr.split("\n")[0].split(",");
        width = Integer.parseInt(split[0]);
        height = Integer.parseInt(split[1]);
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }
}
