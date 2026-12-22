package com.sh.schedule.worker;

import cn.hutool.extra.spring.SpringUtil;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.model.config.StreamerConfig;
import com.sh.common.constant.UploadPlatform;
import com.sh.common.uploader.douyin.DouyinWebRequestSigner;
import com.sh.common.uploader.meituan.MeituanWebSession;
import com.sh.common.uploader.wechat.WechatVideoWebSession;
import com.sh.common.service.WeComBotNotifier;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobExecutionContext;
import org.springframework.core.env.Environment;

import java.io.File;
import java.util.List;
import java.util.concurrent.Semaphore;

/** Proactively refreshes login state for browser-backed creator uploaders. */
@Slf4j
@DisallowConcurrentExecution
public class WebUploaderLoginCheckWorker extends ProcessWorker {
    @Override
    protected void executeJob(JobExecutionContext jobExecutionContext) {
        Environment environment = SpringUtil.getBean(Environment.class);
        String accountSavePath = environment.getProperty("sh.account-save.path");
        if (StringUtils.isBlank(accountSavePath)) {
            throw new IllegalStateException("sh.account-save.path 未配置");
        }
        WeComBotNotifier weComBotNotifier = SpringUtil.getBean(WeComBotNotifier.class);
        checkPlatform(UploadPlatform.DOU_YIN_WEB, accountSavePath, weComBotNotifier);
        checkPlatform(UploadPlatform.WECHAT_VIDEO_WEB, accountSavePath, weComBotNotifier);
        checkPlatform(UploadPlatform.MEI_TUAN_VIDEO, accountSavePath, weComBotNotifier);
    }

    private void checkPlatform(UploadPlatform platform,
                               String accountSavePath,
                               WeComBotNotifier weComBotNotifier) {
        String platformType = platform.getType();
        if (!isPlatformConfigured(platformType)) {
            log.info("No streamer uses {}, skip login-state health check", platformType);
            return;
        }
        Semaphore semaphore = platform.getUploadSlots();
        if (!semaphore.tryAcquire()) {
            log.info("{} is uploading or checking login state, skip this health check",
                    platformType);
            return;
        }

        try {
            File storageStateFile = new File(accountSavePath, platform.getAccountFileName());
            openAndCloseSession(platform, storageStateFile, weComBotNotifier);
            log.info("{} login-state health check succeeded: {}", platformType,
                    storageStateFile.getAbsolutePath());
        } catch (RuntimeException e) {
            String message = platform.getDesc() + "登录态主动检查失败，将在下次检查或上传时重试。\n原因: "
                    + e.getMessage();
            log.error(message, e);
            weComBotNotifier.sendText(message);
        } finally {
            semaphore.release();
        }
    }

    private static void openAndCloseSession(UploadPlatform platform,
                                            File storageStateFile,
                                            WeComBotNotifier weComBotNotifier) {
        switch (platform) {
            case DOU_YIN_WEB:
                try (DouyinWebRequestSigner ignored = new DouyinWebRequestSigner(
                        storageStateFile, weComBotNotifier)) {
                    return;
                }
            case WECHAT_VIDEO_WEB:
                try (WechatVideoWebSession ignored = new WechatVideoWebSession(
                        storageStateFile, weComBotNotifier)) {
                    return;
                }
            case MEI_TUAN_VIDEO:
                try (MeituanWebSession ignored = new MeituanWebSession(
                        storageStateFile, weComBotNotifier)) {
                    return;
                }
            default:
                throw new IllegalArgumentException("不支持登录态检查的平台: " + platform);
        }
    }

    static boolean isPlatformConfigured(String platform) {
        List<StreamerConfig> streamerConfigs = ConfigFetcher.getStreamerInfoList();
        if (streamerConfigs == null || streamerConfigs.isEmpty()) {
            return false;
        }
        for (StreamerConfig streamerConfig : streamerConfigs) {
            if (streamerConfig != null && streamerConfig.getUploadPlatforms() != null
                    && streamerConfig.getUploadPlatforms().contains(platform)) {
                return true;
            }
        }
        return false;
    }
}
