package com.sh.task.worker;

import com.sh.common.utils.DiskSpaceGuard;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

/** 按文件大小和区间校验整场视频及弹幕的 HTTP 响应。 */
@Component
@Slf4j
public class HttpFileDownloader {
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int DISK_CHECK_BYTES = 16 * 1024 * 1024;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(1, TimeUnit.DAYS).followRedirects(false).followSslRedirects(false).build();

    /** 仅在服务端精确确认剩余区间后追加。响应不可用返回 false，临时故障保留断点并抛出异常。 */
    public boolean download(Request request, Path target, long expectedBytes) throws IOException {
        long offset = Files.exists(target) ? Files.size(target) : 0;
        if (offset >= expectedBytes) { throw new IOException("Invalid partial download length"); }
        Request.Builder builder = request.newBuilder().header("Accept-Encoding", "identity");
        if (offset > 0) { builder.header("Range", "bytes=" + offset + "-"); }
        try (Response response = client.newCall(builder.build()).execute()) {
            int status = response.code();
            if (status == 408 || status == 429 || status >= 500) {
                throw new IOException("Temporary download HTTP status: " + status);
            }
            ResponseBody body = response.body();
            long remaining = expectedBytes - offset;
            String range = "bytes " + offset + "-" + (expectedBytes - 1) + "/" + expectedBytes;
            boolean confirmed = offset == 0 ? status == 200 : status == 206 && range.equals(response.header("Content-Range"));
            if (!confirmed || body == null || (body.contentLength() >= 0 && body.contentLength() != remaining)) {
                log.warn("Rejected download response, file: {}, host: {}, status: {}, offset: {}",
                        target.getFileName(), request.url().host(), status, offset);
                return false;
            }
            try (FileOutputStream output = new FileOutputStream(target.toFile(), offset > 0)) {
                long written = copyBounded(body.byteStream(), output, remaining, target.toAbsolutePath().getParent());
                if (written < remaining) { throw new EOFException("Incomplete download body"); }
                if (written > remaining) {
                    output.getChannel().truncate(offset);
                    return false;
                }
                output.getChannel().force(true);
            }
            return true;
        }
    }

    /** 即使没有 Content-Length 也限制实际字节数，落盘时额外检查剩余空间，返回实际写入长度。 */
    private long copyBounded(InputStream input, OutputStream output, long limit, Path directory) throws IOException {
        byte[] buffer = new byte[BUFFER_BYTES];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) { throw new InterruptedIOException("Input download interrupted"); }
            total += count;
            if (total > limit) { return total; }
            if (total % DISK_CHECK_BYTES < count) { DiskSpaceGuard.writing(directory); }
            output.write(buffer, 0, count);
        }
        return total;
    }
}
