package com.sh.config.configuration;

import org.junit.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.MapPropertySource;
import java.util.Collections;
import static org.junit.Assert.*;

public class TaskRoleTest {
    @Test public void onlyTaskExcludesDatabaseAutoConfiguration() {
        for (String role : new String[]{null, "driver", "task"}) {
            StandardEnvironment environment = new StandardEnvironment();
            if (role != null) {
                environment.getPropertySources().addFirst(new MapPropertySource("test",
                        Collections.singletonMap("streammove.mode", role)));
            }
            TaskDatabaseAutoConfigurationFilter filter = new TaskDatabaseAutoConfigurationFilter();
            filter.setEnvironment(environment);
            assertEquals(!"task".equals(role), filter.match(new String[]{
                    "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration"}, null)[0]);
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void invalidRoleCannotStartWithNoWork() {
        TaskDatabaseAutoConfigurationFilter filter = new TaskDatabaseAutoConfigurationFilter();
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Collections.singletonMap("streammove.mode", "unknown")));
        filter.setEnvironment(environment);
        filter.match(new String[0], null);
    }
}
