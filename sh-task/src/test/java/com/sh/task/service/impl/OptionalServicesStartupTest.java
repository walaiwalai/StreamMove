package com.sh.task.service.impl;

import com.sh.task.service.AsrService;
import com.sh.task.service.LlmService;
import com.sh.common.service.OssUploadService;
import com.sh.task.service.impl.asr.AliyunAsrServiceImpl;
import com.sh.common.service.impl.oss.AliyunOssUploadServiceImpl;
import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.util.Collections;
import static org.junit.Assert.*;

public class OptionalServicesStartupTest {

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
