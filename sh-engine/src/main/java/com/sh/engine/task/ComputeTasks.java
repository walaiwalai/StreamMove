package com.sh.engine.task;

import com.alibaba.fastjson.JSONObject;
import com.sh.engine.model.asr.AsrSegment;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.GameFrameDetection;
import com.sh.engine.model.highlight.core.OcrTextDetection;
import com.sh.config.utils.ExecutorPoolUtil;
import com.sh.engine.model.ffmpeg.AudioExtractCmd;
import com.sh.engine.service.AsrService;
import com.sh.engine.service.LlmService;
import com.sh.engine.service.OcrService;
import com.sh.engine.service.OssUploadService;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import org.apache.commons.io.IOUtils;
import org.redisson.api.RExecutorFuture;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import javax.annotation.Resource;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Collections;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.concurrent.Callable;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import java.util.zip.Deflater;

/** driver 准备输入；任务只接收内联数据或临时 HTTP 地址，存储引用不传给 task。 */
@Service
@Slf4j
public class ComputeTasks {
    public static final int OCR_BATCH_SIZE = 8;
    private static final int INLINE_IMAGE_BYTES = 32 * 1024;
    @Resource private ObjectProvider<OssUploadService> objectStore;
    @Resource private TaskClient client;

    /** 单图入口沿用相同的内联/打包规则。 */
    public List<OcrTextDetection> recognize(byte[] image, String fileName) {
        return recognizeBatch(Collections.singletonList(image), Collections.singletonList(fileName)).get(0);
    }

    public List<List<OcrTextDetection>> recognizeBatch(List<byte[]> images, List<String> fileNames) {
        validateImages(images, fileNames);
        List<List<OcrTextDetection>> result = new ArrayList<>();
        for (int from = 0; from < images.size(); from += OCR_BATCH_SIZE) {
            int end = Math.min(from + OCR_BATCH_SIZE, images.size());
            List<byte[]> batch = images.subList(from, end);
            List<String> names = fileNames.subList(from, end);
            result.addAll(execute(TaskType.OCR, keys -> new OcrTask(prepareImages(batch, names, keys))));
        }
        return result;
    }

    /** 整帧批次直接复用 OCR 计算队列，不对每个游戏区域发起 Redis 或 OSS 请求。 */
    public List<GameFrameDetection> detectFrames(HighlightGame game, List<byte[]> images) {
        List<GameFrameDetection> result = execute(TaskType.OCR, keys -> new GameFramesTask(game, images));
        if (result == null || result.size() != images.size()
                || result.stream().anyMatch(frame -> frame == null || frame.getGame() != game)) {
            throw new IllegalStateException("Invalid game frame batch response");
        }
        return result;
    }

    public static final class GameFramesTask implements Callable<List<GameFrameDetection>>, Serializable {
        private static final long serialVersionUID = 1L;
        private final HighlightGame game;
        private final List<byte[]> images;
        @Resource private transient OcrService ocr;

        private GameFramesTask(HighlightGame game, List<byte[]> images) {
            this.game = game;
            this.images = new ArrayList<>(images);
        }

        @Override
        public List<GameFrameDetection> call() throws InterruptedException {
            checkInterrupted();
            return ocr.detectFrames(game, images);
        }
    }

    public List<AsrSegment> transcribeAudio(File audio, int offsetSeconds) {
        if (audio == null || !audio.isFile() || offsetSeconds < 0) {
            throw new IllegalArgumentException("Invalid ASR audio or offset");
        }
        return execute(TaskType.ASR, keys -> new AsrTask(upload(audio, keys), offsetSeconds));
    }

    public List<AsrSegment> transcribeSegment(File video, int start, int end) {
        if (video == null || !video.isFile() || start < 0 || end <= start) {
            throw new IllegalArgumentException("Invalid ASR video interval");
        }
        Path audio = null;
        try {
            audio = Files.createTempFile("compute-input-", ".wav");
            AudioExtractCmd command = new AudioExtractCmd(video, audio.toFile(), start, end - start);
            command.execute(120);
            if (!command.isSuccess()) { throw new IllegalStateException("Audio extraction failed"); }
            return transcribeAudio(audio.toFile(), start);
        } catch (IOException error) {
            throw new IllegalStateException("Cannot prepare ASR input", error);
        } finally {
            deleteTemporary(audio);
        }
    }

    public JSONObject chatText(String prompt) {
        return execute(TaskType.LLM, keys -> new LlmTextTask(prompt));
    }

    public JSONObject chat(List<Content> content) {
        if (content == null || content.isEmpty()) { throw new IllegalArgumentException("Missing model input"); }
        return execute(TaskType.LLM, keys -> {
            List<ModelBlock> blocks = new ArrayList<>();
            List<byte[]> images = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (Content part : content) {
                ModelBlock block = new ModelBlock();
                if (part instanceof TextContent) {
                    block.text = ((TextContent) part).text();
                } else if (part instanceof ImageContent) {
                    appendImage((ImageContent) part, block, images, names);
                } else { throw new IllegalArgumentException("Only text and image model inputs are supported"); }
                blocks.add(block);
            }
            return new LlmTask(blocks, images.isEmpty() ? null : prepareImages(images, names, keys));
        });
    }

    /** 图片协议转换独立于块顺序编排，避免数据 URL 校验嵌套在模型内容循环中。 */
    private void appendImage(ImageContent image, ModelBlock block, List<byte[]> images, List<String> names) {
        String data = image.image().base64Data();
        String mime = image.image().mimeType();
        String url = image.image().url() == null ? null : image.image().url().toString();
        if (url != null && url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma < 0 || !url.substring(0, comma).endsWith(";base64")) {
                throw new IllegalArgumentException("Invalid image data URL");
            }
            mime = url.substring(5, url.indexOf(';')); data = url.substring(comma + 1);
        }
        if (data != null) {
            String extension = "image/png".equals(mime) ? ".png" : "image/webp".equals(mime) ? ".webp"
                    : "image/gif".equals(mime) ? ".gif" : ".jpg";
            block.imageIndex = images.size();
            images.add(Base64.getDecoder().decode(data));
            names.add("image-" + names.size() + extension);
        } else {
            block.url = Objects.requireNonNull(url, "image URL");
        }
        block.detail = image.detailLevel().name();
    }

    private String upload(File file, List<String> keys) {
        if (file.length() > HttpInputs.MAX_COMPUTE_INPUT_BYTES) { throw new IllegalArgumentException("Compute input exceeds size limit"); }
        String key = "compute-input/" + UUID.randomUUID() + suffix(file.getName());
        keys.add(key);
        return objectStore.getObject().uploadAndGetUrl(file, key);
    }

    private ImageBatch prepareImages(List<byte[]> images, List<String> names, List<String> keys) {
        validateImages(images, names);
        long size = images.stream().mapToLong(image -> image.length).sum();
        if (size <= INLINE_IMAGE_BYTES) {
            List<byte[]> data = new ArrayList<>();
            for (byte[] image : images) { data.add(image.clone()); }
            return new ImageBatch(names, data, null);
        }
        Path archive = null;
        try {
            archive = Files.createTempFile("compute-images-", ".zip");
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
                zip.setLevel(Deflater.NO_COMPRESSION);
                for (int index = 0; index < images.size(); index++) {
                    zip.putNextEntry(new ZipEntry(String.valueOf(index)));
                    zip.write(images.get(index));
                    zip.closeEntry();
                }
            }
            return new ImageBatch(names, null, upload(archive.toFile(), keys));
        } catch (IOException error) { throw new IllegalStateException("Cannot prepare image archive", error); }
        finally { deleteTemporary(archive); }
    }

    /** 临时输入只由创建方回收；清理失败保留诊断，不覆盖已经完成的远端结果。 */
    private void deleteTemporary(Path file) {
        if (file == null) { return; }
        try { Files.deleteIfExists(file); }
        catch (IOException error) { log.warn("Compute temporary input cleanup failed, path: {}", file, error); }
    }

    private static void validateImages(List<byte[]> images, List<String> names) {
        Objects.requireNonNull(images, "images"); Objects.requireNonNull(names, "fileNames");
        if (images.size() != names.size()) { throw new IllegalArgumentException("Image/name count mismatch"); }
        for (int index = 0; index < images.size(); index++) {
            if (images.get(index) == null || images.get(index).length == 0
                    || names.get(index) == null || names.get(index).trim().isEmpty()) {
                throw new IllegalArgumentException("Image or filename is empty");
            }
        }
    }

    private static String suffix(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot) : ".jpg";
    }

    private <R> R execute(TaskType type, Function<List<String>, Callable<R>> prepare) {
        if (client.isTaskMode()) { throw new IllegalStateException("Only driver prepares compute inputs"); }
        long started = System.nanoTime();
        List<String> keys = new ArrayList<>();
        RExecutorFuture<R> task;
        try { task = client.submit(type, prepare.apply(keys)); }
        catch (RuntimeException error) { deleteInputs(keys); throw error; }
        // 等待超时或调用线程中断时，执行可能仍在继续；只在原任务终结后删除输入。
        if (!keys.isEmpty()) {
            task.whenCompleteAsync((value, error) -> deleteInputs(keys), ExecutorPoolUtil.getFlushPool());
        }
        log.info("Compute task submitted, type: {}, taskId: {}", type, task.getTaskId());
        try {
            R result = client.result(task);
            log.info("Compute task completed, type: {}, taskId: {}, totalMillis: {}", type, task.getTaskId(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return result;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Compute task wait interrupted", error);
        } catch (ExecutionException | TimeoutException error) {
            throw new IllegalStateException("Compute task failed: " + task.getTaskId(), error);
        }
    }

    private void deleteInputs(List<String> keys) {
        for (String key : keys) {
            try { objectStore.getObject().delete(key); }
            catch (RuntimeException error) { log.warn("Compute input cleanup failed, key: {}, errorType: {}", key, error.getClass().getName()); }
        }
    }

    /** Redisson 可为远端字节码创建独立类加载器，任务调用的共享方法必须公开。 */
    public static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Compute task interrupted");
        }
    }

    public static final class ImageBatch implements Serializable {
        private static final long serialVersionUID = 1L;
        private final List<String> fileNames;
        private final List<byte[]> inline;
        private final String archiveUrl;

        public ImageBatch(List<String> fileNames, List<byte[]> inline, String archiveUrl) {
            this.fileNames = new ArrayList<>(fileNames);
            this.inline = inline;
            this.archiveUrl = archiveUrl;
        }

        public List<String> getFileNames() { return Collections.unmodifiableList(fileNames); }

        /** 在内存中按索引读取，不向磁盘解压文件名。 */
        public List<byte[]> read(HttpInputs http) throws IOException, InterruptedException {
            checkInterrupted();
            if (inline != null) { return inline; }
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            http.read(archiveUrl, archive);
            checkInterrupted();
            List<byte[]> images = new ArrayList<>();
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive.toByteArray()))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    checkInterrupted();
                    if (images.size() >= fileNames.size() || entry.isDirectory()
                            || !entry.getName().equals(String.valueOf(images.size()))) {
                        throw new IOException("Unexpected image archive entry");
                    }
                    ByteArrayOutputStream image = new ByteArrayOutputStream();
                    IOUtils.copy(zip, image);
                    if (image.size() == 0) { throw new IOException("Empty image archive entry"); }
                    images.add(image.toByteArray());
                }
            }
            if (images.size() != fileNames.size()) { throw new IOException("Image archive count mismatch"); }
            return images;
        }

        public String dataUrl(List<byte[]> images, int index) {
            String name = fileNames.get(index);
            String mime = name.endsWith(".png") ? "image/png" : name.endsWith(".webp") ? "image/webp"
                    : name.endsWith(".gif") ? "image/gif" : "image/jpeg";
            return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(images.get(index));
        }
    }

    public static final class OcrTask implements Callable<List<List<OcrTextDetection>>>, Serializable {
        private static final long serialVersionUID = 1L;
        private final ImageBatch images;
        @Resource private transient OcrService ocr;
        @Resource private transient HttpInputs http;

        public OcrTask(ImageBatch images) { this.images = Objects.requireNonNull(images); }

        @Override
        public List<List<OcrTextDetection>> call() throws Exception {
            List<List<OcrTextDetection>> result = new ArrayList<>();
            List<byte[]> data = images.read(http);
            for (int index = 0; index < data.size(); index++) {
                checkInterrupted();
                result.add(ocr.recognize(data.get(index), images.getFileNames().get(index)));
            }
            return result;
        }
    }

    public static final class AsrTask implements Callable<List<AsrSegment>>, Serializable {
        private static final long serialVersionUID = 1L;
        private final String audioUrl;
        private final int offsetSeconds;
        @Resource private transient AsrService asr;
        @Resource private transient HttpInputs http;

        public AsrTask(String audioUrl, int offsetSeconds) {
            if (audioUrl == null || audioUrl.trim().isEmpty() || offsetSeconds < 0) {
                throw new IllegalArgumentException("Invalid ASR input");
            }
            this.audioUrl = audioUrl;
            this.offsetSeconds = offsetSeconds;
        }

        @Override
        public List<AsrSegment> call() throws Exception {
            String name = http.fileName(audioUrl);
            int dot = name.lastIndexOf('.');
            String suffix = dot >= 0 ? name.substring(dot) : ".wav";
            Path audio = Files.createTempFile("compute-asr-", suffix);
            try {
                try (OutputStream out = Files.newOutputStream(audio)) {
                    http.read(audioUrl, out);
                }
                checkInterrupted();
                return asr.transcribeAudio(audio.toFile(), offsetSeconds);
            } finally {
                Files.deleteIfExists(audio);
            }
        }
    }

    /** Redisson 传递的固定多模态块协议，不用 JSON 对象拼接内部输入。 */
    @Getter
    public static final class ModelBlock implements Serializable {
        private static final long serialVersionUID = 1L;
        private String text;
        private Integer imageIndex;
        private String url;
        private String detail;
    }

    public static final class LlmTask implements Callable<JSONObject>, Serializable {
        private static final long serialVersionUID = 1L;
        private final List<ModelBlock> blocks;
        private final ImageBatch images;
        @Resource private transient LlmService llm;
        @Resource private transient HttpInputs http;

        private LlmTask(List<ModelBlock> blocks, ImageBatch images) { this.blocks = new ArrayList<>(blocks); this.images = images; }

        @Override
        public JSONObject call() throws Exception {
            List<Content> content = new ArrayList<>();
            List<byte[]> data = images == null ? Collections.emptyList() : images.read(http);
            for (ModelBlock block : blocks) {
                checkInterrupted();
                if (block.getText() != null) { content.add(TextContent.from(block.getText())); }
                else {
                    String url = block.getImageIndex() != null ? images.dataUrl(data, block.getImageIndex()) : block.getUrl();
                    String detail = block.getDetail();
                    content.add(detail == null ? ImageContent.from(url) : ImageContent.from(url, ImageContent.DetailLevel.valueOf(detail)));
                }
            }
            checkInterrupted();
            return llm.chat(content);
        }
    }

    public static final class LlmTextTask implements Callable<JSONObject>, Serializable {
        private static final long serialVersionUID = 1L;
        private final String prompt;
        @Resource private transient LlmService llm;
        public LlmTextTask(String prompt) { this.prompt = Objects.requireNonNull(prompt, "prompt"); }
        @Override public JSONObject call() throws Exception { checkInterrupted(); return llm.chat(prompt, JSONObject.class); }
    }
}
