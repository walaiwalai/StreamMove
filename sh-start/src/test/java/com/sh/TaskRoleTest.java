package com.sh;

import org.junit.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Collections;

public class TaskRoleTest {
    @Test(expected = IllegalArgumentException.class)
    public void invalidRoleCannotStartWithNoWork() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Collections.singletonMap("streammove.mode", "unknown")));
        new DeploymentProfiles().postProcessEnvironment(environment, null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void cannotActivateBothRoles() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles("task", "driver");
        new DeploymentProfiles().postProcessEnvironment(environment, null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void cannotIncludeDriverInTask() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles("task");
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Collections.singletonMap("spring.profiles.include", "prod,driver")));
        new DeploymentProfiles().postProcessEnvironment(environment, null);
    }

    @Test(expected = IllegalStateException.class)
    public void missingDeploymentFileCannotFallBackToDriver() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Collections.singletonMap("streammove.config", "missing-directory/config.properties")));
        new DeploymentProfiles().postProcessEnvironment(environment, null);
    }
}
