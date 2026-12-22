package com.sh.engine.processor.plugin;

import com.sh.common.constant.RecordingFiles;
import com.google.common.collect.Lists;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.model.config.StreamerConfig;
import com.sh.engine.constant.ProcessPluginEnum;
import com.sh.engine.constant.RecordConstant;
import com.sh.engine.model.StreamerInfoHolder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 视频封面生成插件
 *
 * @Author caiwen
 * @Date 2025 01 12 17 48
 **/
@Component
@Slf4j
public class ThumbnailGeneratePlugin implements VideoProcessPlugin {
    @Override
    public String getPluginName() {
        return ProcessPluginEnum.THUMBNAIL_GEN.getType();
    }

    @Override
    public boolean process(String recordPath) {
        String streamerName = StreamerInfoHolder.getCurStreamerName();
        StreamerConfig streamerConfig = ConfigFetcher.getStreamerInfoByName(streamerName);
        String coverFilePath = streamerConfig.getCoverFilePath();

        File coverFile;
        if (StringUtils.isBlank(coverFilePath)) {
            coverFile = new File(RecordConstant.DEFAULT_THUMBNAIL_URL);
        } else {
            File tmpFile = new File(coverFilePath);
            if (tmpFile.exists()) {
                coverFile = new File(coverFilePath);
            } else {
                coverFile = new File(RecordConstant.DEFAULT_THUMBNAIL_URL);
            }
        }

        genThumbnail(recordPath, coverFile);
        return true;
    }

    @Override
    public int getMaxProcessParallel() {
        return 99;
    }

    /**
     * 生成封面
     *
     * @param recordPath 录制路径
     * @param coverFile  封面本地文件
     */
    public void genThumbnail(String recordPath, File coverFile) {
        File thumbFile = new File(recordPath, RecordConstant.THUMBNAIL_FILE_NAME);

        List<String> lines = buildThumbTitle(recordPath);
        try {
            BufferedImage image = ImageIO.read(coverFile);
            Graphics2D graphics = image.createGraphics();
            try {
                graphics.setFont(new Font("SimSun", Font.BOLD, image.getHeight() / 10));
                graphics.setColor(Color.BLACK);
                FontMetrics metrics = graphics.getFontMetrics();
                int y = (image.getHeight() - lines.size() * metrics.getHeight()) / 2 + metrics.getAscent();
                for (String line : lines) {
                    graphics.drawString(line, (image.getWidth() - metrics.stringWidth(line)) / 2, y);
                    y += metrics.getHeight();
                }
            } finally {
                graphics.dispose();
            }
            ImageIO.write(image, "jpg", thumbFile);
        } catch (IOException error) {
            log.error("Cannot generate recording thumbnail, path: {}", recordPath, error);
        }
    }

    private List<String> buildThumbTitle( String recordPath ) {
        File danmuFile = new File(recordPath, RecordingFiles.DAMAKU_FILE_PREFIX + "P01.mp4");
        String timeV = new File(recordPath).getName();
        String suffix = danmuFile.exists() ? "弹幕版" : " 直播回放";

        List<String> res = Lists.newArrayList();
        LocalDateTime dateTime = LocalDateTime.parse(timeV, DateTimeFormatter.ofPattern(RecordingFiles.RECORDED_AT_FORMAT));
        res.add(dateTime.getYear() + "-" + dateTime.getMonthValue() + "-" + dateTime.getDayOfMonth() + " " + dateTime.getHour() + "时");
        res.add(StreamerInfoHolder.getCurStreamerName() + suffix);
        return res;
    }
}
