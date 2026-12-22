package com.sh;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigFileApplicationListener;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.core.io.support.ResourcePropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** 等 Spring Boot 读取启动参数指定的配置文件后再判断角色，保留独立的 prod 环境标识。 */
public class DeploymentProfiles implements EnvironmentPostProcessor, Ordered {
    @Override
    public int getOrder() {
        return ConfigFileApplicationListener.DEFAULT_ORDER + 1;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String path = environment.getProperty("streammove.config");
        if (path != null) {
            try {
                // 部署值覆盖包内默认值，命令行和系统环境变量仍有更高优先级。
                EncodedResource file = new EncodedResource(new FileSystemResource(path), StandardCharsets.UTF_8);
                ResourcePropertySource deployment = new ResourcePropertySource(file);
                // 沿用挂载文件的去空白规则，避免行尾空格导致角色或 ASR 条件不匹配。
                deployment.getSource().replaceAll((key, value) -> value.toString().trim());
                environment.getPropertySources().addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        deployment);
            } catch (IOException error) {
                throw new IllegalStateException("Cannot read deployment config: " + path, error);
            }
        }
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
