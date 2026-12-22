package com.sh;

import org.springframework.boot.context.config.ConfigFileApplicationListener;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** 在 Spring Boot 读取环境变量与启动参数后、初始化日志前确定角色。 */
@Order(ConfigFileApplicationListener.DEFAULT_ORDER + 1)
final class DeploymentProfiles implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {
    /** 此时容器还未创建，部署参数必须在扫描角色 Bean 之前生效。 */
    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        configure(event.getEnvironment());
    }

    /** Spring 将 STREAMMOVE_MODE 映射为 streammove.mode，角色与 prod 等环境标识共存。 */
    static void configure(ConfigurableEnvironment environment) {
        Set<String> profiles = new HashSet<>(Arrays.asList(environment.getActiveProfiles()));
        Collections.addAll(profiles, environment.getProperty("spring.profiles.include", String[].class, new String[0]));
        String mode = environment.getProperty("streammove.mode", profiles.contains("task") ? "task" : "driver")
                .trim().toLowerCase(Locale.ROOT);
        if (!"driver".equals(mode) && !"task".equals(mode)) {
            throw new IllegalArgumentException("streammove.mode must be driver or task");
        }
        if (profiles.contains("task".equals(mode) ? "driver" : "task")) {
            throw new IllegalArgumentException("Conflicting Driver and Task profiles");
        }
        environment.addActiveProfile(mode);
    }
}
