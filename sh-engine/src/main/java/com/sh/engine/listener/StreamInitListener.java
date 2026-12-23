package com.sh.engine.listener;

import com.alibaba.fastjson.JSON;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.model.config.StreamerConfig;
import com.sh.config.utils.EnvUtil;
import com.sh.common.uploader.Uploader;
import com.sh.common.uploader.PublicationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
public class StreamInitListener implements ApplicationListener<ApplicationReadyEvent> {
    @Resource
    private PublicationService publicationService;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent applicationReadyEvent) {
        printInitInfo();
        initUploader();
    }

    private void printInitInfo() {
        boolean isProd = EnvUtil.isProd();
        log.info("init system success, isProd: {}", isProd);
    }

    private void initUploader() {
        Set<String> platforms = ConfigFetcher.getStreamerInfoList().stream()
                .map(StreamerConfig::getUploadPlatforms)
                .flatMap(Collection::stream)
                .collect(Collectors.toSet());
        for (String platform : platforms) {
            try {
                Uploader uploader = publicationService.getUploader(platform);
                uploader.initUploader();
            } catch (Exception e) {
                log.error("init uploader failed, platform: {}", platform, e);
            }
        }
        log.info("init uploader finish, uploaders: {}", JSON.toJSONString(platforms));
    }
}
