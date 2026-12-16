package com.sh.config.utils;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.TypeReference;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.IOUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * @Author : caiwen
 * @Date: 2024/9/30
 */
@Slf4j
public class FileStoreUtil {
    /** 流式文件摘要，供上传引用和本地接管校验使用，不把媒体整体载入内存。 */
    public static String sha256(File file) throws IOException {
        try (InputStream input = Files.newInputStream(file.toPath())) {
            return DigestUtils.sha256Hex(input);
        }
    }

    /** 文件和目录可靠落盘后提交，写入失败不得被误认为已保存进度。 */
    public static void saveAtomically(File targetFile, Object content) throws IOException {
        Path target = targetFile.toPath().toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path pending = Files.createTempFile(target.getParent(), ".state-", ".pending");
        try {
            try (FileOutputStream output = new FileOutputStream(pending.toFile())) {
                output.write(JSON.toJSONBytes(content));
                output.getChannel().force(true);
            }
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(target.getParent());
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    /** 同步目录项，确保素材移动和任务描述在重启后仍可恢复。 */
    public static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory,
                StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    public static void saveToFile(File targetFile, Object content) {
        try {
            saveAtomically(targetFile, content);
        } catch (IOException error) {
            throw new StreamerRecordException(
                    ErrorEnum.INVALID_PARAM, "Cannot save local state", error);
        }
    }

    public static <T> T loadFromFile(File targetFile, TypeReference<T> typeReference) {
        String contentStr = null;
        try (InputStream inputStream = Files.newInputStream(targetFile.toPath())) {
            contentStr = IOUtils.toString(inputStream, "utf-8");
        } catch (IOException e) {
            log.error("open file fail, savePath: {}", targetFile.getAbsolutePath(), e);
        }
        return JSON.parseObject(contentStr, typeReference);
    }

    public static void saveStringToFile(File targetFile, String content) {
        createFileIfNotExisted(targetFile);

        try {
            IOUtils.write(content, Files.newOutputStream(targetFile.toPath()), "utf-8");
        } catch (IOException e) {
            log.error("write to file fail, savePath: {}", targetFile.getAbsolutePath(), e);
        }
    }

    public static String loadStringFromFile(File targetFile) {
        try (InputStream inputStream = Files.newInputStream(targetFile.toPath())) {
            return IOUtils.toString(inputStream, "utf-8");
        } catch (IOException e) {
            log.error("open file fail, savePath: {}", targetFile.getAbsolutePath(), e);
        }
        return null;
    }

    private static void createFileIfNotExisted(File targetFile) {
        if (targetFile.exists()) {
            return;
        }

        try {
            targetFile.createNewFile();
        } catch (IOException e) {
            log.error("create file fail, savePath: {}", targetFile.getAbsolutePath(), e);
        }
    }
}
