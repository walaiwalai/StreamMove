package com.sh.config.configuration;

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** task 不参与数据源、事务管理器及 MyBatis 的自动装配。 */
public class TaskDatabaseAutoConfigurationFilter implements AutoConfigurationImportFilter, EnvironmentAware {
    private static final Set<String> DATABASE_CONFIGURATIONS = new HashSet<>(Arrays.asList(
            "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
            "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration",
            "org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration",
            "org.mybatis.spring.boot.autoconfigure.MybatisAutoConfiguration",
            "org.springframework.boot.autoconfigure.quartz.QuartzAutoConfiguration"));
    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public boolean[] match(String[] candidates, AutoConfigurationMetadata metadata) {
        String role = environment.getProperty("streammove.mode", "driver");
        boolean task = "task".equalsIgnoreCase(role);
        if (!task && !"driver".equalsIgnoreCase(role)) {
            throw new IllegalArgumentException("streammove.mode must be driver or task");
        }
        boolean[] matches = new boolean[candidates.length];
        for (int i = 0; i < candidates.length; i++) {
            matches[i] = !task || !DATABASE_CONFIGURATIONS.contains(candidates[i]);
        }
        return matches;
    }
}
