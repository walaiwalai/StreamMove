package com.sh.common.media;

import com.sh.common.exception.StreamMoveException;
import org.apache.commons.exec.PumpStreamHandler;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;

/** 本地媒体命令按参数执行，支持文本探测和原始流输出。 */
public final class MediaCmd extends AbstractCmd {
    private static final int COMMAND_TIMEOUT_SECONDS = 120;
    private static final int MAX_OUTPUT_CHARS = 128 * 1024 * 1024;
    private static final int MAX_ERROR_CHARS = 8192;
    public static final long MERGE_TIMEOUT_SECONDS = 3 * 3600L;

    private final StringBuilder output = new StringBuilder();
    private final StringBuilder errors = new StringBuilder();

    /** 文本命令使用 AbstractCmd 的逐行处理，保留受限的探测结果和错误摘要。 */
    private MediaCmd(List<String> arguments) {
        super(arguments, null);
    }

    /** JPEG、音频和逐帧日志直接写入调用者提供的流，避免二进制转文本。 */
    public MediaCmd(List<String> arguments, OutputStream stdout, OutputStream stderr) {
        super(arguments, new PumpStreamHandler(stdout, stderr));
    }

    @Override
    protected void processOutputLine(String line) {
        if (output.length() <= MAX_OUTPUT_CHARS) { output.append(line).append('\n'); }
    }

    @Override
    protected void processErrorLine(String line) {
        if (errors.length() < MAX_ERROR_CHARS) {
            errors.append(line, 0, Math.min(line.length(), MAX_ERROR_CHARS - errors.length())).append('\n');
        }
    }

    /** 执行无需读取输出的命令，超时返回 false，启动或退出失败沿用原命令异常。 */
    public static boolean run(long timeoutSeconds, List<String> arguments) {
        MediaCmd cmd = new MediaCmd(arguments);
        cmd.execute(timeoutSeconds);
        return cmd.isNormalExit();
    }

    /** 短媒体命令统一检查超时与退出结果，异常保留原因，不暴露完整参数。 */
    public static String command(String... args) throws IOException, InterruptedException {
        return command(COMMAND_TIMEOUT_SECONDS, args);
    }

    /** 按指定的秒数限制单次媒体命令，正常退出后返回标准输出。 */
    public static String command(long timeoutSeconds, String... args) throws IOException, InterruptedException {
        MediaCmd cmd = new MediaCmd(Arrays.asList(args));
        try {
            cmd.execute(timeoutSeconds);
        } catch (StreamMoveException error) {
            if (Thread.currentThread().isInterrupted()) {
                InterruptedException interrupted = new InterruptedException("Media command interrupted");
                interrupted.initCause(error);
                throw interrupted;
            }
            throw new IOException("Local media command failed: " + new File(args[0]).getName()
                    + ", stderr: " + cmd.errorDetails(), error);
        }
        if (!cmd.isNormalExit()) { throw new IOException("Local media command timed out"); }
        if (cmd.output.length() > MAX_OUTPUT_CHARS) { throw new IOException("Media command output exceeds limit"); }
        return cmd.output.toString();
    }

    /** 过滤诊断中的签名链接和凭据。 */
    private String errorDetails() {
        return errors.toString()
                .replaceAll("(?i)https?://[^\\s\"<>]+", "[redacted-url]")
                .replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._~+/-]+=*", "$1[redacted]")
                .replaceAll("(?im)((?:token|authorization|cookie|password|api[_-]?key)[\"\\t :=]+)[^\\r\\n]+",
                        "$1[redacted]");
    }
}
