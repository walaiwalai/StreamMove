package com.sh.engine.service.impl;

import com.sh.engine.service.AsrService;
import com.sh.engine.service.LlmService;
import com.sh.engine.service.OssUploadService;
import com.sh.engine.service.impl.asr.AliyunAsrServiceImpl;
import com.sh.engine.service.impl.oss.AliyunOssUploadServiceImpl;
import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.util.Collections;
import java.util.Arrays;
import com.sh.engine.service.OcrService;
import com.sh.engine.task.highlight.HighlightTaskHandler;
import com.sh.engine.service.impl.asr.WhisperAsrServiceImpl;
import static org.junit.Assert.*;

public class OptionalServicesStartupTest {

    @Test public void driverDoesNotLoadMediaAnalysisOrTaskProcessing() {
        for (String provider : Arrays.asList("whisper", "aliyun")) {
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                        Collections.singletonMap("asr.provider", provider)));
                context.register(OcrService.class, LlmServiceImpl.class, AliyunAsrServiceImpl.class,
                        WhisperAsrServiceImpl.class, HighlightTaskHandler.class);
                context.refresh();
                assertTrue(context.getBeansOfType(OcrService.class).isEmpty());
                assertTrue(context.getBeansOfType(AsrService.class).isEmpty());
                assertTrue(context.getBeansOfType(LlmService.class).isEmpty());
                assertTrue(context.getBeansOfType(HighlightTaskHandler.class).isEmpty());
            }
        }
    }

    @Test
    public void startsWithoutOptionalServiceConfiguration() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                    "role", Collections.singletonMap("streammove.mode", "task")));
            context.register(AliyunAsrServiceImpl.class, AliyunOssUploadServiceImpl.class, LlmServiceImpl.class);
            context.refresh();

            assertNotNull(context.getBean(AsrService.class));
            assertNotNull(context.getBean(OssUploadService.class));
            assertNotNull(context.getBean(LlmService.class));
        }
    }
}
