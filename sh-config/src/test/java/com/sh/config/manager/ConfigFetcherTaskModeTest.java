package com.sh.config.manager;

import com.sh.config.repo.StreamerRepoService;
import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Collections;

import static org.junit.Assert.assertTrue;

public class ConfigFetcherTaskModeTest {
    @Test
    public void taskStartupExcludesDatabaseConfigurationBeans() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role",
                    Collections.singletonMap("streammove.mode", "task")));
            context.register(ConfigFetcher.class, CommonParamRefresher.class);
            context.refresh();
            assertTrue(context.getBeansOfType(ConfigFetcher.class).isEmpty());
            assertTrue(context.getBeansOfType(CommonParamRefresher.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerRepoService.class).isEmpty());
        }
    }
}
