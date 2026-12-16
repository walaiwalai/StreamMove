package com.sh.schedule;

import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Collections;

import static org.junit.Assert.assertTrue;

public class TaskModeRegistrationTest {
    @Test
    public void taskModeDoesNotLoadBusinessCronOrStartQuartz() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role",
                    Collections.singletonMap("streammove.mode", "task")));
            context.register(ProcessWorkerRegistryManager.class, StreamerRecordProcessScheduler.class);
            context.refresh();
            assertTrue(context.getBeansOfType(ProcessWorkerRegistryManager.class).isEmpty());
            assertTrue(context.getBeansOfType(StreamerRecordProcessScheduler.class).isEmpty());
        }
    }
}
