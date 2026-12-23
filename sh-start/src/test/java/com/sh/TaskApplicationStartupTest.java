package com.sh;

import com.sh.common.delivery.RecordingJobQueue;
import com.sh.common.uploader.Uploader;
import com.sh.common.uploader.PublicationService;
import com.sh.task.highlight.HighlightProcessor;
import com.sh.common.constant.UploadPlatform;
import com.sh.config.manager.CommonParamRefresher;
import com.sh.config.manager.ConfigFetcher;
import com.sh.config.repo.StreamerRepoService;
import com.sh.engine.processor.checker.AbstractRoomChecker;
import com.sh.engine.listener.StreamInitListener;
import com.sh.engine.manager.RecordStateMachine;
import com.sh.common.service.OssUploadService;
import com.sh.engine.delivery.RecordingObjectStore;
import com.sh.task.worker.RecordingTaskProcessor;
import com.sh.task.service.AsrService;
import com.sh.task.service.impl.asr.AliyunAsrServiceImpl;
import com.sh.task.service.impl.asr.WhisperAsrServiceImpl;
import com.sh.schedule.ProcessWorkerRegistryManager;
import com.sh.schedule.StreamerRecordProcessScheduler;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.quartz.Scheduler;
import com.sh.common.service.WeComBotNotifier;
import com.sh.config.manager.CommonParamCache;
import com.sh.config.manager.StatusManager;
import com.sh.config.mapper.*;
import com.sh.task.TaskStatusController;
import org.springframework.boot.*;
import org.springframework.context.*;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** 完整应用装配测试；只替换网络基础设施，不替换业务 Bean 或数据库配置。 */
public class TaskApplicationStartupTest {
    @Rule
    public TemporaryFolder videos = new TemporaryFolder();

    @Configuration
    static class TestNetworks {
        @Bean RedisConnectionFactory redisConnectionFactory() {
            return mock(RedisConnectionFactory.class, RETURNS_DEEP_STUBS);
        }
    }

    /** 解析实际入口的 Bean 定义，避免连接 Driver 的数据库或启动录制调度。 */
    @Test public void driverOnlyScansRecordingAndSharedModules() {
        for (String mode : new String[]{null, "driver"}) {
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                Map<String, Object> properties = new HashMap<>();
                if (mode != null) {
                    properties.put("STREAMMOVE_MODE", mode);
                    properties.put("ASR_PROVIDER", "whisper");
                }
                properties.put("DB_URL", "jdbc:mysql://unused/driver");
                properties.put("SYSTEM_ENV_FLAG", "sample");
                context.setEnvironment(deployment(properties));
                context.getEnvironment().setActiveProfiles("prod");
                DeploymentProfiles.configure(context.getEnvironment());
                context.register(StreamerRecordApplication.class);
                ConfigurationClassPostProcessor processor = new ConfigurationClassPostProcessor();
                processor.setEnvironment(context.getEnvironment());
                processor.postProcessBeanDefinitionRegistry(context.getDefaultListableBeanFactory());
                assertTrue(Arrays.asList(context.getEnvironment().getActiveProfiles()).containsAll(Arrays.asList("driver", "prod")));
                assertEquals("jdbc:mysql://unused/driver", context.getEnvironment().getProperty("spring.datasource.url"));
                assertEquals("sample", context.getEnvironment().getProperty("system.env.flag"));
                assertEquals("com.mysql.cj.jdbc.Driver", context.getEnvironment().getProperty("spring.datasource.driver-class-name"));
                assertEquals("classpath:mapper/*.xml", context.getEnvironment().getProperty("mybatis.mapper-locations"));
                assertNull(context.getEnvironment().getProperty("spring.autoconfigure.exclude"));
                if (mode == null) { assertNull(context.getEnvironment().getProperty("asr.provider")); }
                assertTrue(context.containsBeanDefinition("outerApiRoomChecker"));
                assertTrue(context.containsBeanDefinition("recordStateMachine"));
                assertTrue(context.containsBeanDefinition("videoMergeService"));
                assertTrue(context.containsBeanDefinition("streamerRecordProcessScheduler"));
                assertTrue(context.containsBeanDefinition("recordingJobQueue"));
                assertTrue(context.containsBeanDefinition("weComBotNotifier"));
                assertTrue(context.containsBeanDefinition("configFetcher"));
                assertTrue(context.containsBeanDefinition("commonParamCache"));
                assertTrue(context.containsBeanDefinition("sysController"));
                assertTrue(context.containsBeanDefinition("driverRecordingDelivery"));
                assertTrue(context.containsBeanDefinition("publicationService"));
                assertTrue(context.containsBeanDefinition("biliWebUploader"));
                assertTrue(context.containsBeanDefinition("aliyunOssUploadServiceImpl"));
                for (String name : context.getBeanDefinitionNames()) {
                    String type = context.getBeanDefinition(name).getBeanClassName();
                    assertFalse(name, type != null && type.startsWith("com.sh.task."));
                }
            }
        }
    }

    /** 以真实环境变量的命名规则测试，隔离宿主机参数和日志路径。 */
    private StandardEnvironment deployment(Map<String, Object> variables) {
        StandardEnvironment environment = new StandardEnvironment();
        String env = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        String system = StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(env, new SystemEnvironmentPropertySource(env, variables));
        environment.getPropertySources().replace(system, new MapPropertySource(system, Collections.emptyMap()));
        return environment;
    }

    @Test public void taskEnvironmentEnablesWhisperWithoutCloudOrDriver() throws IOException {
        Map<String, Object> variables = new HashMap<>();
        File logs = videos.newFolder("whisper-logs");
        variables.put("LOGGING_FILE_PATH", logs.getPath());
        variables.put("ASR_PROVIDER", "whisper");
        variables.put("ASR_WHISPER_URL", "http://localhost:9000/asr");
        variables.put("PERSON_MASK_URL", "http://localhost:9010/person-mask");
        variables.put("LLM_MODEL_NAME", "test-model");
        verifyTaskStartup("whisper", logs, variables);
    }

    @Test public void taskUsesDefaultAsrAndAppHomeLogs() {
        verifyTaskStartup("aliyun", new File(videos.getRoot(), "logs"), new HashMap<>());
    }

    /** 通过实际启动入口验证变量注入、日志路径、组件选择和角色隔离。 */
    private void verifyTaskStartup(String provider, File logs, Map<String, Object> variables) {
        SpringApplication application = StreamerRecordApplication.application();
        application.addPrimarySources(Collections.singleton(TestNetworks.class));
        application.setWebApplicationType(WebApplicationType.NONE);
        variables.put("APP_HOME", videos.getRoot().getPath());
        variables.put("STREAMMOVE_MODE", "task");
        variables.put("SPRING_PROFILES_ACTIVE", "prod");
        variables.put("REDIS_HOST", "redis.test");
        variables.put("ALIST_SERVER_HOST", "unused");
        variables.put("ALIST_SERVER_USERNAME", "unused");
        variables.put("ALIST_SERVER_PASSWORD", "unused");
        variables.put("OCR_SERVER_HOST", "unused");
        application.setEnvironment(deployment(variables));
        application.setDefaultProperties(Collections.singletonMap("spring.main.allow-bean-definition-overriding", "true"));
        try (ConfigurableApplicationContext context = application.run()) {
            assertEquals("redis.test", context.getEnvironment().getProperty("spring.redis.host"));
            assertEquals(variables.getOrDefault("PERSON_MASK_URL", ""), context.getEnvironment().getProperty("highlight.person-mask.url"));
            assertEquals(variables.getOrDefault("LLM_MODEL_NAME", ""), context.getEnvironment().getProperty("langchain4j.open-ai.model-name"));
            assertTrue(Arrays.asList(context.getEnvironment().getActiveProfiles()).containsAll(Arrays.asList("task", "prod")));
            String[] files = logs.list((dir, name) -> name.startsWith("common-default.log."));
            assertTrue("Deployment log path must apply before Logback starts", files != null && files.length > 0);
            assertEquals("/api", context.getEnvironment().getProperty("server.servlet.context-path"));
            assertEquals(provider, context.getEnvironment().getProperty("asr.provider"));
            assertEquals("fun-asr", context.getEnvironment().getProperty("asr.aliyun.model"));
            assertEquals("upos-cs-upcdntx.bilivideo.com", context.getEnvironment().getProperty("recording.upos.download-host"));
            assertNull(context.getEnvironment().getProperty("mybatis.mapper-locations"));
            assertNull(context.getEnvironment().getProperty("spring.datasource.driver-class-name"));
            assertNull(context.getEnvironment().getProperty("sh.init-config.path"));
            assertTrue(context.getBeansOfType(AbstractRoomChecker.class).isEmpty());
            assertNotNull(context.getBean(RecordingJobQueue.class));
            assertTaskUploaders(context);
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
            assertNotNull(context.getBean(RecordingTaskProcessor.class));
            assertNotNull(context.getBean(HighlightProcessor.class));
            assertFalse(context.containsBean("driverRecordingDelivery"));
            assertFalse(context.containsBean("videoMergeService"));
            assertTrue(context.containsBean("highlightVideoRenderer"));
            assertEquals("aliyun".equals(provider) ? AliyunAsrServiceImpl.class : WhisperAsrServiceImpl.class,
                    context.getBean(AsrService.class).getClass());
            assertEquals("ready", context.getBean(TaskStatusController.class).status());
            assertNotNull(context.getBean(WeComBotNotifier.class));
            assertTrue(context.getBeansOfType(CommonParamCache.class).isEmpty());
            assertTrue(context.getBeansOfType(StatusManager.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerMapper.class).isEmpty());
            assertTrue(context.getBeansOfType(CommonParamMapper.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerWorkMapper.class).isEmpty());
            assertTrue(context.getBeansOfType(RecordingObjectStore.class).isEmpty());
            assertEquals("aliyun".equals(provider) ? 1 : 0, context.getBeansOfType(OssUploadService.class).size());
        }
    }

    /** Task 的发布服务只能找到当前容器的上传器。 */
    private void assertTaskUploaders(ConfigurableApplicationContext context) {
        PublicationService service = context.getBean(PublicationService.class);
        assertNull(service.getUploader("BILI_WEB"));
        assertEquals("douyin-cookies.json", UploadPlatform.DOU_YIN_WEB.getAccountFileName());
        assertEquals("wechat-video-cookies.json", UploadPlatform.WECHAT_VIDEO_WEB.getAccountFileName());
        assertEquals("meituan-cookies.json", UploadPlatform.MEI_TUAN_VIDEO.getAccountFileName());
        for (String platform : Arrays.asList("DOU_YIN_WEB", "WECHAT_VIDEO_WEB", "MEI_TUAN_VIDEO",
                "ALI_PAN", "BAIDU_PAN", "QUARK_PAN", "UC_PAN", "TIAN_YI_PAN", "ALY_OSS")) {
            Uploader uploader = service.getUploader(platform);
            assertNotNull(platform, uploader);
            assertSame(uploader, context.getBean(uploader.getClass()));
            assertEquals(1, UploadPlatform.of(platform).getUploadSlots().availablePermits());
        }
        assertFalse(context.containsBean("biliWebUploader"));
    }
}
