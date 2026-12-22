package com.sh.config.utils;

import cn.hutool.extra.spring.SpringUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Profiles;

/**
 * @Author caiwen
 * @Date 2024 02 02 21 27
 **/
@Slf4j
public class EnvUtil {
    public static boolean isProd() {
        if (SpringUtil.getApplicationContext() == null) {
            log.info("applicationContext not inited !!!");
            return false;
        }
        return SpringUtil.getApplicationContext().getEnvironment().acceptsProfiles(Profiles.of("prod"));
    }

    public static String getEnvValue(String key) {
        if (SpringUtil.getApplicationContext() == null) {
            log.info("applicationContext not inited !!!");
            return null;
        }
        return SpringUtil.getApplicationContext().getEnvironment()
                .getProperty(key, String.class);
    }

    public static Integer getEnvInt(String key) {
        if (SpringUtil.getApplicationContext() == null) {
            log.info("applicationContext not inited !!!");
            return null;
        }
        return SpringUtil.getApplicationContext().getEnvironment()
                .getProperty(key, Integer.class);
    }

    public static Boolean getEnvBoolean(String key) {
        if (SpringUtil.getApplicationContext() == null) {
            log.info("applicationContext not inited !!!");
            return null;
        }
        return SpringUtil.getApplicationContext().getEnvironment()
                .getProperty(key, Boolean.class);
    }
}
