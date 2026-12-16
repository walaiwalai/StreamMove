package com.sh.engine.task;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.redisson.api.RPermitExpirableSemaphore;
import org.redisson.api.RedissonClient;
import org.redisson.misc.CompletableFutureWrapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import com.sh.engine.service.OssUploadService;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class TaskTestObjects {
    static ComputeTasks computeTasks(TaskClient client, OssUploadService store) throws Exception {
        ObjectProvider<OssUploadService> provider =
                Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getObject()).thenReturn(store);
        ComputeTasks tasks = new ComputeTasks();
        set(tasks, "client", client);
        set(tasks, "objectStore", provider);
        return tasks;
    }
    static TaskClient client(RedissonClient redis) {
        try {
            if (Mockito.mockingDetails(redis).isMock()) {
                RPermitExpirableSemaphore permits = Mockito.mock(RPermitExpirableSemaphore.class);
                Mockito.when(permits.tryReleaseAsync(ArgumentMatchers.anyString()))
                        .thenReturn(new CompletableFutureWrapper<Boolean>(true));
                Mockito.when(redis.getPermitExpirableSemaphore(ArgumentMatchers.anyString())).thenReturn(permits);
                Mockito.when(permits.tryAcquire(ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(),
                        ArgumentMatchers.any())).thenReturn("test-permit");
            }
            TaskClient client = new TaskClient();
            set(client, "computeRedissonClient", redis);
            Method init = TaskClient.class.getDeclaredMethod("init");
            init.setAccessible(true); init.invoke(client); return client;
        } catch (ReflectiveOperationException | InterruptedException error) { throw new AssertionError(error); }
    }
    static ComputeTaskWorkers workers(TaskClient client, ConfigurableListableBeanFactory factory) {
        try {
            ComputeTaskWorkers workers = new ComputeTaskWorkers();
            set(workers, "client", client); set(workers, "beanFactory", factory); return workers;
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }
}
