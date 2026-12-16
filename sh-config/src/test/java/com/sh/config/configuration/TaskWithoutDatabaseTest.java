package com.sh.config.configuration;

import com.sh.config.manager.*;
import com.sh.config.mapper.*;
import com.sh.config.repo.*;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import javax.sql.DataSource;
import static org.junit.Assert.*;

public class TaskWithoutDatabaseTest {
    @Configuration
    @EnableAutoConfiguration
    @ComponentScan("com.sh.config")
    public static class TaskApplication {
        @Bean public RedisConnectionFactory redisConnectionFactory() {
            return Mockito.mock(RedisConnectionFactory.class,
                    Mockito.RETURNS_DEEP_STUBS);
        }
    }

    @Test public void taskStartsWithoutAnyDatabaseBeanOrDatasourceParameters() {
        SpringApplication application = new SpringApplication(TaskApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        try (ConfigurableApplicationContext context = application.run("--streammove.mode=task",
                "--system.env.flag=test", "--spring.config.location=optional:file:/nonexistent-streammove-test-config/")) {
            assertTrue(context.getBeansOfType(DataSource.class).isEmpty());
            assertTrue(context.getBeansOfType(SqlSessionFactory.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerMapper.class).isEmpty());
            assertTrue(context.getBeansOfType(CommonParamMapper.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerWorkMapper.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerRepoService.class).isEmpty());
            assertTrue(context.getBeansOfType(ConfigFetcher.class).isEmpty());
            assertTrue(context.getBeansOfType(CommonParamRefresher.class).isEmpty());
            assertNotNull(context.getBean(CommonParamCache.class));
        }
    }
}
