package com.sh.task.highlight;

import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** 宿主机只接收已遮挡广告的摄像头小图，返回同尺寸的人像灰度 PNG。 */
@Slf4j
@Component
public class AppleVisionClient {
    private static final MediaType PNG = MediaType.parse("image/png");
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int CALL_SECONDS = 10;
    @Value("${highlight.person-mask.url:}")
    private String url;

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS).callTimeout(CALL_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false).retryOnConnectionFailure(false).build();

    /** 抠图是可选步骤。未配置、服务不可用或无有效人像时由封面保留原摄像头。 */
    Optional<BufferedImage> personMask(BufferedImage camera) throws IOException {
        if (url == null || url.trim().isEmpty()) { return Optional.empty(); }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!ImageIO.write(camera, "png", bytes) || bytes.size() > MAX_BYTES) {
                throw new IOException("Invalid camera PNG");
            }
            Request request = new Request.Builder().url(url).post(RequestBody.create(PNG, bytes.toByteArray())).build();
            try (Response response = client.newCall(request).execute()) {
                if (response.code() == 204) { return Optional.empty(); }
                if (response.code() != 200 || response.body() == null || !PNG.equals(response.body().contentType())
                        || response.body().contentLength() <= 0 || response.body().contentLength() > MAX_BYTES) {
                    throw new IOException("Invalid person mask response, HTTP " + response.code());
                }
                return Optional.of(readMask(response.body().byteStream(), camera));
            }
        } catch (IOException | RuntimeException error) {
            if (Thread.currentThread().isInterrupted()) { throw new IOException("Person mask interrupted", error); }
            log.warn("Person mask unavailable, keeping camera inset ({})", error.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 先检查 PNG 头中的尺寸，只解码与摄像头裁图逐像素对应的蒙版。 */
    private BufferedImage readMask(InputStream input, BufferedImage camera) throws IOException {
        ImageReader reader = ImageIO.getImageReadersByFormatName("png").next();
        try (MemoryCacheImageInputStream stream = new MemoryCacheImageInputStream(input)) {
            reader.setInput(stream);
            if (reader.getWidth(0) != camera.getWidth() || reader.getHeight(0) != camera.getHeight()) {
                throw new IOException("Invalid person mask dimensions");
            }
            return reader.read(0);
        } finally { reader.dispose(); }
    }
}
