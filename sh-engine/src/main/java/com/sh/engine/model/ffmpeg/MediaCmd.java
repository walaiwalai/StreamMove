package com.sh.engine.model.ffmpeg;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.config.exception.StreamerRecordException;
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
    private static final double DURATION_TOLERANCE_SECONDS = .25;
    private static final int MAX_ERROR_CHARS = 8192;
    private static final String TITLE_FORMAT = "streammove-highlight-title-v1";

    private final StringBuilder output = new StringBuilder();
    private final StringBuilder errors = new StringBuilder();

    /** 文本命令使用 AbstractCmd 的逐行处理，保留受限的探测结果和错误摘要。 */
    public MediaCmd(List<String> arguments) {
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

    /** ffprobe 只读取调用方声明的字段。 */
    private static JSONObject probe(File video, String fields) throws IOException, InterruptedException {
        return JSON.parseObject(command("ffprobe", "-v", "error", "-show_entries", fields, "-of", "json", video.getAbsolutePath()));
    }

    /** 粗剪与精剪共用容器时长探测，不依赖对方的业务组件。 */
    public static double duration(File video) throws IOException, InterruptedException {
        JSONObject metadata = probe(video, "format=duration");
        double seconds = metadata.getJSONObject("format").getDoubleValue("duration");
        if (!Double.isFinite(seconds) || seconds <= 0) { throw new IOException("Invalid media duration"); }
        return seconds;
    }

    /** 标题随成片原子交付，参数数组保证引号等内容不被 shell 解释；音视频流直接复制。 */
    public static void writeTitle(File source, File target, String title) throws IOException, InterruptedException {
        if (source == null || target == null || title == null || title.trim().isEmpty()
                || source.getCanonicalFile().equals(target.getCanonicalFile())) {
            throw new IllegalArgumentException("Title remux requires nonempty text and a separate output");
        }
        command("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", source.toString(), "-map", "0",
                "-c", "copy", "-metadata", "title=" + title, "-metadata", "comment=" + TITLE_FORMAT,
                "-movflags", "+faststart", target.toString());
        if (!title.equals(title(target))) { throw new IOException("Title metadata does not match rendered cover"); }
    }

    /** 只读本程序明确交付的标题，旧成片可能继承源片标题，不能拿它替换原封面文案。 */
    public static String title(File clip) throws IOException, InterruptedException {
        JSONObject metadata = probe(clip, "format_tags=title,comment");
        JSONObject format = metadata.getJSONObject("format");
        JSONObject tags = format == null ? null : format.getJSONObject("tags");
        if (tags == null || !TITLE_FORMAT.equals(tags.getString("comment"))) { return ""; }
        String title = tags.getString("title");
        if (title == null || title.trim().isEmpty()) { throw new IOException("Generated media title is missing"); }
        return title;
    }

    /** 校验音视频轨、时长与完整解码，返回实测时长，避免粗剪再次探测同一文件。 */
    public static double validateClip(File clip, double expected) throws IOException, InterruptedException {
        JSONObject metadata = probe(clip, "format=duration:stream=codec_type,width,height,duration");
        double actual = metadata.getJSONObject("format").getDoubleValue("duration");
        boolean video = false, audio = false;
        for (Object value : metadata.getJSONArray("streams")) {
            JSONObject stream = (JSONObject) value;
            String type = stream.getString("codec_type");
            if (!"video".equals(type) && !"audio".equals(type)) { continue; }
            video |= "video".equals(type) && stream.getIntValue("width") > 0 && stream.getIntValue("height") > 0;
            audio |= "audio".equals(type);
            // 容器时长只反映最长轨，不能让完整的音轨掩盖视频缺帧。
            double duration = stream.getDoubleValue("duration");
            if (!Double.isFinite(duration) || duration <= 0 || Math.abs(duration - actual) > DURATION_TOLERANCE_SECONDS) {
                throw new IOException("Unexpected media track duration");
            }
        }
        if (!video || !audio || !Double.isFinite(actual) || actual <= 0
                || !Double.isFinite(expected) || Math.abs(actual - expected) > DURATION_TOLERANCE_SECONDS) {
            throw new IOException("Unexpected materialized clip duration");
        }
        command("ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", clip.toString(), "-f", "null", "-");
        return actual;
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
        } catch (StreamerRecordException error) {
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
