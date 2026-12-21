package com.sh.engine.task;

import com.sh.config.configuration.TaskMode;
import com.sh.config.utils.DiskSpaceGuard;
import okhttp3.*;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

/** 按文件大小和区间校验整场视频及弹幕的 HTTP 响应。 */
@Component
@TaskMode
public class HttpInputs {
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int DISK_CHECK_BYTES = 16 * 1024 * 1024;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(1, TimeUnit.DAYS).followRedirects(false).followSslRedirects(false).build();

    /** 大文件按本地长度续传，仅在服务端精确确认剩余区间后追加。 */
    public boolean downloadRequest(Request request, Path target, long expectedBytes) throws IOException {
        long offset = Files.exists(target) ? Files.size(target) : 0;
        if (offset >= expectedBytes) { throw new IOException("Invalid partial download length"); }
        Request.Builder builder = request.newBuilder().header("Accept-Encoding", "identity");
        if (offset > 0) { builder.header("Range", "bytes=" + offset + "-"); }
        try (Response response = client.newCall(builder.build()).execute()) {
            if (response.code() == 404 || response.code() == 410) { return false; }
            ResponseBody body = body(response);
            long remaining = expectedBytes - offset;
            String range = "bytes " + offset + "-" + (expectedBytes - 1) + "/" + expectedBytes;
            if (offset == 0 ? response.code() != 200
                    : response.code() != 206 || !range.equals(response.header("Content-Range"))) {
                throw new IOException("Unexpected download range");
            }
            if (body.contentLength() >= 0 && body.contentLength() != remaining) {
                throw new IOException("Download declared length mismatch");
            }
            try (FileOutputStream output = new FileOutputStream(target.toFile(), offset > 0)) {
                long written = copyBounded(body.byteStream(), output, remaining, target.toAbsolutePath().getParent());
                if (written != remaining) { throw new IOException("Downloaded input length mismatch"); }
                output.getChannel().force(true);
            }
            return true;
        }
    }

    /** 无效响应不读取正文，防止错误页或授权参数进入日志。 */
    private ResponseBody body(Response response) throws IOException {
        if (!response.isSuccessful() || response.body() == null) {
            throw new IOException("Input download HTTP status: " + response.code());
        }
        return response.body();
    }

    /** 即使没有 Content-Length 也限制实际字节数，落盘时额外检查剩余空间，返回实际写入长度。 */
    private long copyBounded(InputStream input, OutputStream output, long limit, Path directory) throws IOException {
        byte[] buffer = new byte[BUFFER_BYTES];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) { throw new InterruptedIOException("Input download interrupted"); }
            total += count;
            if (total > limit) { throw new IOException("Input exceeds size limit"); }
            if (total % DISK_CHECK_BYTES < count) { DiskSpaceGuard.writing(directory); }
            output.write(buffer, 0, count);
        }
        return total;
    }
}
