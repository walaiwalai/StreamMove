package com.sh.config.manager;

import com.alibaba.fastjson.JSON;
import com.sh.config.model.config.CommonParamKey;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Collections;
import java.util.List;

/**
 * 按当前环境读取通用参数。写入由 driver 的 CommonParamRefresher 负责。
 */
@Slf4j
@Component
public class CommonParamCache {
    public static final int DEFAULT_FAILED_UPLOAD_HOURS = 24;
    static final String CACHE_KEY_PREFIX = "streamCommonParam:";

    @Resource
    private CacheManager cacheManager;
    @Value("${system.env.flag}")
    private String currentEnv;

    /**
     * 读取当前环境的参数。
     */
    public String get(CommonParamKey key) {
        return cacheManager.getHashValue(CACHE_KEY_PREFIX + currentEnv, key.getKey());
    }

    /**
     * 读取整数参数；未配置时返回默认值，非法数字直接报错。
     */
    public int getInt(CommonParamKey key, int defaultValue) {
        String value = get(key);
        return StringUtils.isBlank(value) ? defaultValue : Integer.parseInt(value.trim());
    }

    /**
     * 读取 JSON 字符串数组；未配置时返回空列表。
     */
    public List<String> getStringList(CommonParamKey key) {
        return getStringList(key, Collections.emptyList());
    }

    /**
     * 读取 JSON 字符串数组；未配置时返回空列表。
     */
    public List<String> getStringList(CommonParamKey key, List<String> defaultList) {
        String value = get(key);
        if (StringUtils.isBlank(value)) {
            return Collections.emptyList();
        }
        List<String> items = JSON.parseArray(value, String.class);
        return items == null ? defaultList : items;
    }

    /** 整场与精彩首次投稿失败后使用同一保留参数，缺失时沿用原默认值。 */
    public int failedUploadHours() {
        int hours = getInt(CommonParamKey.FAILED_UPLOAD_DELETE_HOURS, DEFAULT_FAILED_UPLOAD_HOURS);
        return hours > 0 ? hours : DEFAULT_FAILED_UPLOAD_HOURS;
    }
}
