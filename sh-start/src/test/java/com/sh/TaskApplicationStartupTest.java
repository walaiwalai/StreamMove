package com.sh;

import com.sh.config.manager.CommonParamRefresher;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.repo.StreamerRepoService;
import com.sh.engine.listener.StreamInitListener;
import com.sh.engine.manager.RecordStateMachine;
import com.sh.engine.service.OssUploadService;
import com.sh.engine.task.highlight.CandidateObjectStore;
import com.sh.engine.task.highlight.DriverHighlightReceipts;
import com.sh.engine.task.highlight.HighlightTaskHandler;
import com.sh.schedule.ProcessWorkerRegistryManager;
import com.sh.schedule.StreamerRecordProcessScheduler;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.Test;
import org.quartz.Scheduler;
import org.redisson.api.*;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.*;
import org.springframework.context.*;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import javax.sql.DataSource;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 完整应用装配测试；只替换网络基础设施，不替换业务 Bean 或数据库配置。 */
public class TaskApplicationStartupTest {
    @Configuration
    static class TestNetworks {
        @Bean RedisConnectionFactory redisConnectionFactory() {
            return mock(RedisConnectionFactory.class, RETURNS_DEEP_STUBS);
        }
        @Bean RedissonClient computeRedissonClient() {
            RedissonClient redis = mock(RedissonClient.class);
            when(redis.getPermitExpirableSemaphore(anyString())).thenReturn(mock(RPermitExpirableSemaphore.class));
            when(redis.getExecutorService(anyString())).thenReturn(mock(RScheduledExecutorService.class));
            when(redis.getStream(anyString(), any())).thenReturn(mock(RStream.class));
            when(redis.getBucket(anyString(), any())).thenReturn(mock(RBucket.class));
            return redis;
        }
    }

    @Test public void fullTaskApplicationHasNoDatabaseRecordingOrDriverConfiguration() {
        SpringApplication application = new SpringApplication(StreamerRecordApplication.class, TestNetworks.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        Map<String, Object> properties = new HashMap<>();
        properties.put("spring.main.allow-bean-definition-overriding", "true");
        properties.put("streammove.mode", "task"); properties.put("system.env.flag", "task-test");
        properties.put("asr.provider", "whisper"); properties.put("asr.whisper.url", "http://localhost:9000/asr");
        for (String key : Arrays.asList("ocr.server.host", "ocr.server.port", "live.api.server.host", "live.api.server.port",
                "live.api.server.token", "alist.server.host", "alist.server.port", "alist.server.username", "alist.server.password",
                "streamerrecord.io.name", "streamerrecord.io.password", "wecom.corp.id", "wecom.agent.id", "wecom.agent.secret",
                "wecom.event.token", "wecom.event.encoding-aes-key", "wecom.webhook.secret")) { properties.put(key, "unused"); }
        for (String key : Arrays.asList("sh.video-save.path", "sh.account-save.path")) {
            properties.put(key, System.getProperty("java.io.tmpdir") + "/streammove-startup-test");
        }
        application.setDefaultProperties(properties);
        try (ConfigurableApplicationContext context = application.run("--spring.config.location=file:/nonexistent-task-test.properties")) {
            assertTrue(context.getBeansOfType(DataSource.class).isEmpty());
            assertTrue(context.getBeansOfType(Scheduler.class).isEmpty());
            assertTrue(context.getBeansOfType(SqlSessionFactory.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerRepoService.class).isEmpty());
            assertTrue(context.getBeansOfType(ConfigFetcher.class).isEmpty());
            assertTrue(context.getBeansOfType(RecordStateMachine.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamInitListener.class).isEmpty());
            assertTrue(context.getBeansOfType(CommonParamRefresher.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerRecordProcessScheduler.class).isEmpty());
            assertTrue(context.getBeansOfType(ProcessWorkerRegistryManager.class).isEmpty());
            assertNotNull(context.getBean(HighlightTaskHandler.class));
            assertTrue(context.getBeansOfType(CandidateObjectStore.class).isEmpty());
            assertTrue(context.getBeansOfType(OssUploadService.class).isEmpty());
            assertTrue(context.getBeansOfType(DriverHighlightReceipts.class).isEmpty());
        }
    }
}
