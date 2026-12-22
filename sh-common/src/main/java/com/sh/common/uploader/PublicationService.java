package com.sh.common.uploader;

import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import lombok.extern.slf4j.Slf4j;
import com.sh.common.model.storage.RecordingProgress;
import com.sh.common.constant.UploadPlatform;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;
import java.util.concurrent.Semaphore;

/** 按平台执行发布，忙时跳过，只记录实际尝试过的发布进度。 */
@Component
@Slf4j
public class PublicationService {
    @Resource
    private List<Uploader> uploaders;

    /** 只查找当前角色已装配的上传器。 */
    public Uploader getUploader(String platform) {
        for (Uploader uploader : uploaders) {
            if (uploader.getType().equals(platform)) { return uploader; }
        }
        return null;
    }

    /** BUSY 表示尚未尝试，不触发失败通知或保留期计时。 */
    public enum PublicationResult { SUCCESS, FAILED, BUSY }

    /** 单平台交付边界。许可忙时留待下一轮，平台故障不能中断其他目标。 */
    public PublicationResult publish(String platform, UploadRequest request) {
        Uploader uploader = getUploader(platform);
        UploadPlatform target = UploadPlatform.of(platform);
        if (uploader == null || target == null) {
            throw new StreamMoveException(ErrorCode.INVALID_PARAM, "Uploader unavailable: " + platform);
        }
        Semaphore permit = target.getUploadSlots();
        if (!permit.tryAcquire()) { return PublicationResult.BUSY; }
        String path = request.getRecordPath();
        try {
            RecordingProgress status = RecordingProgress.loadFromFile(path);
            if (status.isFinishPost(platform)) { return PublicationResult.SUCCESS; }
            boolean success = performUpload(uploader, request);
            RecordingProgress latest = RecordingProgress.loadFromFile(path);
            if (success) { latest.finishPost(platform); } else { latest.failPost(platform); }
            latest.writeSelfToFile(path);
            return success ? PublicationResult.SUCCESS : PublicationResult.FAILED;
        } finally {
            permit.release();
        }
    }

    /** 保留录像预处理失败可继续投稿的约定，中断立即退出本轮发布。 */
    private static boolean performUpload(Uploader uploader, UploadRequest request) {
        try {
            try { uploader.preProcess(request.getRecordPath()); }
            catch (RuntimeException error) {
                if (Thread.currentThread().isInterrupted()) { throw error; }
                log.error("Upload preprocessing failed, platform: {}", uploader.getType(), error);
            }
            if (Thread.currentThread().isInterrupted()) { throw new InterruptedException("Upload cancelled"); }
            return uploader.upload(request);
        } catch (Exception error) {
            if (error instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                throw new StreamMoveException(ErrorCode.PROCESS_LATER, "Publication interrupted", error);
            }
            log.error("Upload failed, platform: {}, path: {}", uploader.getType(), request.getRecordPath(), error);
            return false;
        }
    }
}
