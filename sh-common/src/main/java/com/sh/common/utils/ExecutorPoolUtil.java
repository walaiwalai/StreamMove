package com.sh.common.utils;

import lombok.Getter;

import java.util.concurrent.*;

/**
 * 线程池工具类
 *
 * @Author caiwen
 * @Date 2024 09 28 10 26
 **/
public class ExecutorPoolUtil {
    private static final int CORE_COUNT = Runtime.getRuntime().availableProcessors();

    @Getter
    private static final ScheduledExecutorService flushPool = Executors.newScheduledThreadPool(CORE_COUNT);
}
