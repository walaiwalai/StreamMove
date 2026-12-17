package com.sh.engine.model.ffmpeg;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.exec.*;
import org.apache.commons.lang3.SystemUtils;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 命令行基础类
 *
 * @Author caiwen
 * @Date 2025 02 09 11 43
 **/
@Slf4j
public abstract class AbstractCmd {
    // 长录制与短探测不互相排队。容量耗尽立即拒绝，避免超时后才启动命令。
    private static final int MAX_CONCURRENT_COMMANDS = 64;
    private static final ExecutorService CMD_EXECUTOR = new ThreadPoolExecutor(
            0, MAX_CONCURRENT_COMMANDS, 60, TimeUnit.SECONDS, new SynchronousQueue<>(),
            new ThreadFactoryBuilder().setNameFormat("cmd-exec-%d").setDaemon(true).build(),
            new ThreadPoolExecutor.AbortPolicy());

    private volatile ExecuteWatchdog watchdog;
    private final AtomicBoolean isTimeout = new AtomicBoolean(false);
    /**
     * 默认值，表示未执行或执行失败
     */
    private int exitCode = -1;

    private long startTime;


    protected String command;
    private CommandLine argumentCommand;
    private ExecuteStreamHandler streamHandler;

    protected AbstractCmd(String command) {
        this.command = command;
    }

    /** 参数数组和原始输出流供二进制媒体命令使用，不经过 shell 或文本行解码。 */
    protected AbstractCmd(List<String> arguments, ExecuteStreamHandler streamHandler) {
        if (arguments == null || arguments.isEmpty()) {
            throw new IllegalArgumentException("Empty command arguments");
        }
        argumentCommand = new CommandLine(arguments.get(0));
        for (String value : arguments.subList(1, arguments.size())) {
            argumentCommand.addArgument(value, false);
        }
        this.streamHandler = streamHandler;
    }

    /** 保留原字符串命令的 shell 语义；参数数组命令直接执行。 */
    private CommandLine buildCommandLine() {
        if (argumentCommand != null) {
            return argumentCommand;
        }
        CommandLine cmdLine;
        if (SystemUtils.IS_OS_WINDOWS) {
            cmdLine = CommandLine.parse("cmd.exe");
            cmdLine.addArgument("/c");
        } else {
            cmdLine = CommandLine.parse("/bin/sh");
            cmdLine.addArgument("-c");
        }

        cmdLine.addArgument(command, false);
        return cmdLine;
    }

    /** 默认处理文本行；媒体子类可提供二进制输出流。 */
    private ExecuteStreamHandler outputHandler() {
        if (streamHandler != null) {
            return streamHandler;
        }
        return new PumpStreamHandler(
                new LogOutputStream() {
                    @Override
                    protected void processLine(String line, int level) {
                        processOutputLine(line);
                    }
                },
                new LogOutputStream() {
                    @Override
                    protected void processLine(String line, int level) {
                        processErrorLine(line);
                    }
                });
    }

    public void execute(long timeoutSeconds) {
        isTimeout.set(false);
        exitCode = -1;
        if (Thread.currentThread().isInterrupted()) {
            throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_ERROR, "Command cancelled before execution", new InterruptedException());
        }
        CommandLine cmdLine = buildCommandLine();
        log.info("Starting command, type: {}, timeoutSeconds: {}", getClass().getSimpleName(), timeoutSeconds);

        DefaultExecutor executor = new DefaultExecutor();

        // 设置超时监控
        this.watchdog = new CommandWatchdog(TimeUnit.SECONDS.toMillis(timeoutSeconds));
        executor.setWatchdog(watchdog);

        executor.setStreamHandler(outputHandler());

        startTime = System.currentTimeMillis();
        try {
            CompletableFuture<Integer> future = CompletableFuture.supplyAsync(() -> {
                try {
                    return executor.execute(cmdLine);
                } catch (ExecuteException e) {
                    exitCode = e.getExitValue();
                    throw new StreamerRecordException(ErrorEnum.CMD_EXIT_CODE_UN_NORMAL, "Command exited abnormally", e);
                } catch (IOException e) {
                    throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_ERROR, "Command IO failed", e);
                }
            }, CMD_EXECUTOR);

            exitCode = future.get(timeoutSeconds, TimeUnit.SECONDS);
            log.info("Command completed, type: {}, durationSeconds: {}",
                    getClass().getSimpleName(), (System.currentTimeMillis() - startTime) / 1000);
        } catch (InterruptedException e) {
            try {
                killProcess();
            } finally {
                Thread.currentThread().interrupt();
            }
            throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_ERROR, "Command interrupted, type: " + getClass().getSimpleName(), e);
        } catch (Exception e) {
            handleFailure(e);
        }
    }

    /** 保留既有超时标志契约，其他执行失败按原错误码传播并保留原因。 */
    private void handleFailure(Exception e) {
        long endTime = System.currentTimeMillis();
        // 1. 超时场景
        if (e instanceof TimeoutException || watchdog.killedProcess()) {
            isTimeout.set(true);
            killProcess();
            log.info("Command timed out, type: {}, durationSeconds: {}",
                    getClass().getSimpleName(), (endTime - startTime) / 1000);
        } else {
            // 2. 非超时异常：区分类型（还原原逻辑）
            Throwable rootCause = e.getCause();
            if (rootCause instanceof RuntimeException && rootCause.getCause() instanceof IOException) {
                IOException ioEx = (IOException) rootCause.getCause();
                if (ioEx instanceof ExecuteException) {
                    // 命令执行返回非0退出码（原逻辑的ExecuteException场景）
                    log.info("Command failed, type: {}, exitCode: {}", getClass().getSimpleName(), exitCode);
                    throw new StreamerRecordException(ErrorEnum.CMD_EXIT_CODE_UN_NORMAL, "Command exited abnormally", e);
                } else {
                    // 普通IO异常（原逻辑的IOException场景）
                    log.info("Command IO error, type: {}", getClass().getSimpleName());
                    throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_ERROR, "Command execution failed", e);
                }
            } else {
                // 其他未知异常（原逻辑的兜底Exception）
                log.info("Unexpected command error, type: {}", getClass().getSimpleName());
                throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_ERROR, "Command execution failed", e);
            }
        }
    }

    /** Commons Exec 1.3 的 destroyProcess 会等待 start，拒绝执行或启动失败时永远等不到。 */
    private static final class CommandWatchdog extends ExecuteWatchdog {
        private boolean started;
        private boolean cancelRequested;

        private CommandWatchdog(long timeoutMillis) {
            super(timeoutMillis);
        }

        @Override
        public synchronized void start(Process process) {
            super.start(process);
            started = true;
            if (cancelRequested) {
                super.destroyProcess();
            }
        }

        @Override
        public synchronized void destroyProcess() {
            if (started) {
                super.destroyProcess();
            } else {
                // 中断可能先于进程启动，迟到的进程仍需终止。
                cancelRequested = true;
            }
        }
    }

    public void killProcess() {
        if (watchdog != null) {
            watchdog.destroyProcess();
        }
    }

    public boolean isTimeout() {
        return isTimeout.get();
    }

    /**
     * 判断命令是否是正常退出
     *
     * @return true 如果命令正常退出，false 如果命令超时、抛出异常或退出码非零
     */
    public boolean isNormalExit() {
        return !isTimeout.get() && exitCode == 0;
    }

    protected int getExitCode() {
        return exitCode;
    }

    protected long getStartTime() {
        return startTime;
    }

    /**
     * 处理正常输出
     *
     * @param line
     */
    protected abstract void processOutputLine(String line);

    /**
     * 处理错误输出
     *
     * @param line
     */
    protected abstract void processErrorLine(String line);
}
