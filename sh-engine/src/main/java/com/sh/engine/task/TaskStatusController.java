package com.sh.engine.task;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import javax.annotation.Resource;

/** task 健康检查不依赖 driver 的管理控制器和数据库。 */
@RestController
@ConditionalOnProperty(name = "streammove.mode", havingValue = "task")
public class TaskStatusController {
    @Resource private ComputeTaskWorkers workers;
    @GetMapping("/task/status")
    public String status() {
        return workers.hasRegisteredWorkers() ? "ready" : "starting";
    }
}
