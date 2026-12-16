package com.sh.engine.processor.plugin.highlight;

import com.sh.config.exception.*;
import com.sh.config.utils.VideoFileUtil;
import com.sh.engine.constant.*;
import com.sh.engine.model.highlight.core.*;
import com.sh.engine.processor.plugin.VideoProcessPlugin;
import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.stream.Collectors;

/** driver 游戏插件只召回与交付候选；所有精剪在 task 的本地素材上执行。 */
public abstract class AbstractHighlightCutPlugin implements VideoProcessPlugin {
    @Resource private DriverHighlightDelivery delivery;
    @Resource private HighlightTimelineProvider timeline;

    @Override
    public final boolean process(String recordPath) {
        try {
            List<File> videos = sourceFiles(recordPath);
            if (videos.isEmpty()) { return true; }
            HighlightProcessContext context = new HighlightProcessContext(recordPath, videos,
                    new File(recordPath, ".highlight-work/" + getPluginName().toLowerCase(Locale.ROOT)));
            return delivery.deliver(context, game(), timeline);
        } catch (IOException | InterruptedException | RuntimeException error) {
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER,
                    "Candidate handoff is incomplete, plugin: " + getPluginName() + ", path: " + recordPath, error);
        }
    }

    /** 候选召回只读取原录像，不把历史成片再次作为输入。 */
    private List<File> sourceFiles(String recordPath) {
        return VideoFileUtil.listRecordedFiles(recordPath).stream()
                .filter(file -> !RecordConstant.HL_VIDEO.equals(file.getName()))
                .sorted(Comparator.comparingInt(VideoFileUtil::getVideoIndex).thenComparing(File::getName))
                .collect(Collectors.toList());
    }

    @Override
    public int getMaxProcessParallel() { return 1; }

    @Override
    public final String getPluginName() { return game().getPlugin(); }

    /** 游戏决定插件标识和默认成片布局。 */
    protected abstract HighlightGame game();
}
