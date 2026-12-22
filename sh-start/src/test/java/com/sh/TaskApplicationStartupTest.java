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
import java.nio.file.Files;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** 完整应用装配测试；只替换网络基础设施，不替换业务 Bean 或数据库配置。 */
public class TaskApplicationStartupTest {
    @Rule public TemporaryFolder videos = new TemporaryFolder();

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
                    properties.put("streammove.mode", mode);
                    properties.put("asr.provider", "whisper");
                }
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role", properties));
                context.getEnvironment().setActiveProfiles("prod");
                new DeploymentProfiles().postProcessEnvironment(context.getEnvironment(), null);
                context.register(StreamerRecordApplication.class);
                ConfigurationClassPostProcessor processor = new ConfigurationClassPostProcessor();
                processor.setEnvironment(context.getEnvironment());
                processor.postProcessBeanDefinitionRegistry(context.getDefaultListableBeanFactory());
                assertTrue(Arrays.asList(context.getEnvironment().getActiveProfiles()).containsAll(Arrays.asList("driver", "prod")));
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

    @Test public void fullTaskApplicationHasNoDatabaseRecordingOrDriverConfiguration() throws IOException {
        verifyTaskStartup("whisper", "--streammove.config=", "asr.provider=whisper  ");
        verifyTaskStartup("aliyun", "--streammove.config=");
    }

    @Test public void previousDeploymentLocationStillSelectsTaskWithoutDatabase() throws IOException {
        verifyTaskStartup("whisper", "--spring.config.location=file:",
                "spring.profiles.active=prod", "server.servlet.context-path=/api", "asr.provider=whisper");
    }

    /** 旧入口用完整配置替换默认文件，新入口只需提供部署差异。 */
    private void verifyTaskStartup(String provider, String option, String... extraProperties) throws IOException {
        SpringApplication application = new SpringApplication(StreamerRecordApplication.class, TestNetworks.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        Map<String, Object> properties = new HashMap<>();
        properties.put("spring.main.allow-bean-definition-overriding", "true");
        application.setDefaultProperties(properties);
        File config = videos.newFile(provider + ".properties");
        List<String> values = new ArrayList<>(Arrays.asList("streammove.mode=task",
                "asr.whisper.url=http://localhost:9000/asr", "ocr.server.host=unused", "ocr.server.port=1",
                "alist.server.host=unused", "alist.server.port=1", "alist.server.username=unused",
                "alist.server.password=unused", "logging.file.path=" + videos.getRoot(),
                "sh.video-save.path=" + videos.getRoot(), "sh.account-save.path=" + videos.getRoot()));
        Collections.addAll(values, extraProperties);
        Files.write(config.toPath(), values);
        try (ConfigurableApplicationContext context = application.run("--spring.profiles.active=prod",
                option + config.getAbsolutePath())) {
            assertTrue(Arrays.asList(context.getEnvironment().getActiveProfiles()).containsAll(Arrays.asList("task", "prod")));
            assertEquals("/api", context.getEnvironment().getProperty("server.servlet.context-path"));
            assertEquals(provider, context.getEnvironment().getProperty("asr.provider"));
            assertEquals("fun-asr", context.getEnvironment().getProperty("asr.aliyun.model"));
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
