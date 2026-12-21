package com.sh.engine.task;

import com.sh.config.configuration.TaskMode;
import com.sh.engine.task.highlight.HighlightTaskLifecycle;
import org.springframework.web.bind.annotation.*;
import javax.annotation.Resource;

/** task 健康检查不依赖 driver 的管理控制器和数据库。 */
@RestController
@TaskMode
public class TaskStatusController {
    @Resource private HighlightTaskLifecycle lifecycle;
    @GetMapping("/task/status")
    public String status() {
        return lifecycle.isRunning() ? "ready" : "starting";
    }
}
