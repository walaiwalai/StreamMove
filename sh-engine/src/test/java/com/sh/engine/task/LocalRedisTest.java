package com.sh.engine.task;

import org.junit.*;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

/** 每个用例独占临时 Redis 进程，固定队列测试永远不连接已有实例。 */
public abstract class LocalRedisTest {
    private Process redisProcess;
    protected int port;
    private Path redisDirectory;

    @Before
    public void startRedis() throws Exception {
        String executable = System.getProperty("task.test.redis-server");
        Assume.assumeTrue("Set -Dtask.test.redis-server to run isolated Redis integration tests",
                executable != null && Files.isExecutable(Paths.get(executable)));
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        redisDirectory = Files.createTempDirectory("streammove-redis-test-");
        redisProcess = new ProcessBuilder(executable, "--bind", "127.0.0.1", "--port", String.valueOf(port),
                "--save", "", "--appendonly", "no", "--dir", redisDirectory.toString())
                .redirectErrorStream(true).redirectOutput(redisDirectory.resolve("redis.log").toFile()).start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (Socket ignored = new Socket("127.0.0.1", port)) { return; }
            catch (IOException waiting) { Thread.sleep(20); }
        }
        throw new IllegalStateException("Isolated Redis did not start");
    }

    @After
    public void stopRedis() throws Exception {
        if (redisProcess != null) {
            redisProcess.destroy();
            if (!redisProcess.waitFor(5, TimeUnit.SECONDS)) { redisProcess.destroyForcibly().waitFor(); }
        }
        if (redisDirectory != null) {
            Files.deleteIfExists(redisDirectory.resolve("redis.log"));
            Files.deleteIfExists(redisDirectory);
        }
    }
}
