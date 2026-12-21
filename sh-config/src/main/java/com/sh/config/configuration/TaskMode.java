package com.sh.config.configuration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.lang.annotation.*;

/** 仅在 Task 装配整场录像下载、识别和剪辑组件。 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ConditionalOnProperty(name = "streammove.mode", havingValue = "task")
public @interface TaskMode {
}
