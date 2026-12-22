package com.sh.engine.processor.plugin;

import com.sh.config.utils.EnvUtil;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.engine.service.VideoMergeService;
import com.sh.common.service.WeComBotNotifier;
import cn.hutool.core.io.file.FileNameUtil;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * @Author caiwen
 * @Date 2025 08 09 00 33
 **/
@Component
public class TsToMP4TransferPlugin implements VideoProcessPlugin {
    @Resource
    private VideoMergeService videoMergeService;
    @Resource
    private WeComBotNotifier weComBotNotifier;

    @Override
    public String getPluginName() {
        return ProcessPluginEnum.TS_2_MP4_TRANSFER.getType();
    }

    @Override
    public boolean process(String recordPath) {
        // 只有录像才能进行合并
        List<File> tsFiles = FileUtils.listFiles(new File(recordPath), FileFilterUtils.suffixFileFilter(".ts"), null)
                .stream()
                .sorted(Comparator.comparingLong(File::lastModified))
                .collect(Collectors.toList());
        for (File tsFile : tsFiles) {
            File mp4File = new File(tsFile.getParent(), FileNameUtil.getPrefix(tsFile) + ".mp4");
            if (mp4File.exists()) {
                continue;
            }

            if (!videoMergeService.ts2Mp4(tsFile)) {
                weComBotNotifier.sendText("ts文件转换成MP4失败！路径为：" + tsFile.getAbsolutePath());
                return false;
            }
            if (EnvUtil.isProd()) { FileUtils.deleteQuietly(tsFile); }
        }
        return true;
    }

    @Override
    public int getMaxProcessParallel() {
        return 1;
    }
}
