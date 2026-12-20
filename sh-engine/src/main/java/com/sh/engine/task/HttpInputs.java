package com.sh.engine.task;

import com.sh.config.utils.DiskSpaceGuard;
import okhttp3.*;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** 候选及短计算输入共用 HTTP 资源边界；不持有桶、对象 key 或存储凭据。 */
@Component
public class HttpInputs {
    public static final long MAX_COMPUTE_INPUT_BYTES = 64L * 1024 * 1024;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int DISK_CHECK_BYTES = 16 * 1024 * 1024;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES).followRedirects(false).followSslRedirects(false).build();

    /** 签名地址只作为请求输入，不参与文件名和错误信息。 */
    private HttpUrl parse(String url) throws IOException {
        HttpUrl input = HttpUrl.parse(url == null ? "" : url);
        if (input == null || !input.username().isEmpty() || !input.password().isEmpty() || input.fragment() != null) {
            throw new IOException("Invalid HTTP input authorization");
        }
        return input;
    }

    /** 短计算输入允许不定长，写入调用方提供的流，不接管该流的生命周期。 */
    public void read(String url, OutputStream output) throws IOException {
        Request request = new Request.Builder().url(parse(url)).build();
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = body(response);
            if (body.contentLength() > MAX_COMPUTE_INPUT_BYTES) { throw new IOException("Compute input exceeds size limit"); }
            copyBounded(body.byteStream(), output, MAX_COMPUTE_INPUT_BYTES, null);
        }
    }

    /** 按约定长度流式写入临时文件。只有资源明确不存在才返回 false，其他失败留给上层重试。 */
    public boolean download(String url, Path target, long expectedBytes) throws IOException {
        return downloadRequest(new Request.Builder().url(parse(url)).build(), target, expectedBytes);
    }

    /** 候选下载可携带已校验的临时请求头；沿用禁止跳转、流式限制和强制落盘。 */
    public boolean downloadRequest(Request request, Path target, long expectedBytes) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            if (response.code() == 404 || response.code() == 410) { return false; }
            ResponseBody body = body(response);
            if (body.contentLength() >= 0 && body.contentLength() != expectedBytes) {
                throw new IOException("Download declared length mismatch");
            }
            try (FileOutputStream output = new FileOutputStream(target.toFile())) {
                long written = copyBounded(body.byteStream(), output, expectedBytes, target.toAbsolutePath().getParent());
                if (written != expectedBytes) { throw new IOException("Downloaded input length mismatch"); }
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
            if (directory != null && total % DISK_CHECK_BYTES < count) { DiskSpaceGuard.writing(directory); }
            output.write(buffer, 0, count);
        }
        return total;
    }

    /** 临时授权的查询参数不能进入文件名、OCR 诊断或模型输入。 */
    public String fileName(String url) throws IOException {
        HttpUrl input = parse(url);
        return input.pathSegments().get(input.pathSegments().size() - 1);
    }
}
