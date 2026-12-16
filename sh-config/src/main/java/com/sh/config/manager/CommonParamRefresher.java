package com.sh.config.manager;

import com.sh.config.configuration.DriverMode;
import com.sh.config.mapper.CommonParamMapper;
import com.sh.config.model.dao.CommonParamDO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.*;

/** driver 独占数据库参数刷新；task 只读取 Redis 或任务参数。 */
@Component
@DriverMode
@Slf4j
public class CommonParamRefresher {
    private static final String CACHE_KEY_PREFIX = "streamCommonParam:";
    @Resource
    private CommonParamMapper commonParamMapper;
    @Resource
    private CacheManager cacheManager;
    @Value("${system.env.flag}")
    private String currentEnv;

    /**
     * 启动及手动刷新时，将当前环境的数据库参数替换到对应的 Redis Hash。
     */
    @PostConstruct
    public void refresh() {
        List<CommonParamDO> params = commonParamMapper.selectByEnv(currentEnv);
        Map<String, String> values = new HashMap<>();
        for (CommonParamDO param : params) {
            values.put(param.getKey(), param.getValue());
        }

        replaceEnv(currentEnv, values);
    }

    /** 将数据库中各环境的参数分别刷新到对应的 Redis Hash。 */
    public void refreshAll() {
        Map<String, Map<String, String>> valuesByEnv = new HashMap<>();
        for (CommonParamDO param : commonParamMapper.selectAll()) {
            valuesByEnv.computeIfAbsent(param.getEnv(), env -> new HashMap<>())
                    .put(param.getKey(), param.getValue());
        }
        valuesByEnv.putIfAbsent(currentEnv, new HashMap<>());
        for (Map.Entry<String, Map<String, String>> entry : valuesByEnv.entrySet()) {
            replaceEnv(entry.getKey(), entry.getValue());
        }
    }

    /** 替换指定环境的缓存，并记录不含参数值的刷新结果。 */
    private void replaceEnv(String env, Map<String, String> values) {
        cacheManager.replaceHash(CACHE_KEY_PREFIX + env, values);
        log.info("Common parameters refreshed, env: {}, count: {}", env, values.size());
    }

}
