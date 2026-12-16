package com.sh.config.configuration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.lang.annotation.*;

/** 仅在 driver 装配依赖数据库及录制调度的组件。 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ConditionalOnProperty(name = "streammove.mode", havingValue = "driver", matchIfMissing = true)
public @interface DriverMode {
}
