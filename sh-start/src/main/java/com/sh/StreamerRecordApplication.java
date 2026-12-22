package com.sh;

import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.PropertySource;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * @author caiWen
 * @date 2023/1/23 9:51
 */
@SpringBootApplication(scanBasePackages = {"com.sh.common", "cn.hutool.extra.spring"})
public class StreamerRecordApplication {
    @Configuration(proxyBeanMethods = false)
    @Profile("driver")
    @PropertySource("classpath:application-driver.properties")
    @ComponentScan({"com.sh.config", "com.sh.engine", "com.sh.schedule"})
    static class DriverComponents {
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("task")
    @PropertySource("classpath:application-task.properties")
    @ComponentScan("com.sh.task")
    static class TaskComponents {
    }

    public static void main(String[] args) {
        SpringApplication.run(StreamerRecordApplication.class, args);
    }
}
