package com.sh.task;

import com.sh.task.worker.RecordingTaskScheduler;
import org.springframework.web.bind.annotation.*;
import javax.annotation.Resource;

/** task 健康检查不依赖 driver 的管理控制器和数据库。 */
@RestController
public class TaskStatusController {
    @Resource
    private RecordingTaskScheduler scheduler;
    @GetMapping("/task/status")
    public String status() {
        return scheduler.isRunning() ? "ready" : "starting";
    }
}
