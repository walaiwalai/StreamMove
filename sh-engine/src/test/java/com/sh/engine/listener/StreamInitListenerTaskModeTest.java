package com.sh.engine.listener;

import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Collections;

import static org.junit.Assert.assertTrue;

public class StreamInitListenerTaskModeTest {
    @Test
    public void taskReadyDoesNotInitializeUploadersWithoutStreamerConfiguration() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role",
                    Collections.singletonMap("streammove.mode", "task")));
            context.register(StreamInitListener.class);
            context.refresh();
            assertTrue(context.getBeansOfType(StreamInitListener.class).isEmpty());
        }
    }
}
