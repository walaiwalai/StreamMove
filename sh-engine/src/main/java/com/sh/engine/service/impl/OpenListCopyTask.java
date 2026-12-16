package com.sh.engine.service.impl;

import com.alibaba.fastjson.annotation.JSONField;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.engine.constant.UploadPlatformEnum;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.lang3.StringUtils;

import java.util.Locale;

/** OpenList v4.2.10 复制任务快照。状态码来自 tache v0.2.2，不能用百分比判断成功。 */
@Getter
@Setter
final class OpenListCopyTask {
    private String id;
    private Integer state;
    private Double progress;
    @JSONField(name = "total_bytes")
    private Long totalBytes;

    /** 只接受本次任务的结果，排队时 OpenList 尚未取得源文件大小。 */
    void validate(String taskId, long fileSize) {
        if (StringUtils.isBlank(id) || !id.equals(taskId) || state == null || progress == null
                || !Double.isFinite(progress) || progress < 0 || progress > 100
                || totalBytes == null || totalBytes < 0 || (totalBytes > 0 && totalBytes != fileSize)) {
            throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR, "Invalid OpenList task response, task=" + taskId);
        }
    }

    /** 仅成功终态进入云端核验。 */
    boolean succeeded() {
        return state == 2;
    }

    /** 按驱动上报口径描述阶段，重试期间不沿用上一次尝试的百分比。 */
    String describe(UploadPlatformEnum platform) {
        switch (state) {
            case 0:
                return "stage=queued";
            case 1:
                return runningProgress(platform);
            case 2:
                return "stage=verifying";
            case 3:
                return "stage=canceling";
            case 6:
                return "stage=failing";
            case 5:
            case 8:
            case 9:
                return "stage=retrying state=" + state;
            case 4:
            case 7:
                throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR,
                        "OpenList copy stopped, task=" + id + ", state=" + state);
            default:
                throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR,
                        "Unknown OpenList task state, task=" + id + ", state=" + state);
        }
    }

    /**
     * v4.2.10 本地源无预计算哈希。夸克前半段计算哈希，后半段的前 95% 按确认的分片字节更新。
     * 百度按本轮需要的分片数加提交步骤计数，不能换算为已传字节。
     */
    private String runningProgress(UploadPlatformEnum platform) {
        if (platform == UploadPlatformEnum.QUARK_PAN) {
            double fraction = quarkFraction();
            if (fraction <= 0) {
                return "stage=preparing confirmedParts=0% taskProgress=" + percent(progress);
            }
            if (fraction >= 1) {
                return "stage=finalizing";
            }
            return "stage=uploading confirmedParts=" + percent(fraction * 100)
                    + " confirmedBytes=" + Math.round(totalBytes * fraction);
        }
        if (progress == 100) {
            return "stage=finalizing";
        }
        if (platform == UploadPlatformEnum.BAIDU_PAN && progress == 0) {
            return "stage=preparing taskProgress=0%";
        }
        return "stage=uploading taskProgress=" + percent(progress);
    }

    /** 夸克任务的 50% 到 97.5% 对应分片上传阶段。 */
    private double quarkFraction() {
        return (progress - 50) / 47.5;
    }

    /** 仅在连续两次采样都处于上传阶段时，按实际间隔计算分片确认速度。 */
    String speed(UploadPlatformEnum platform, OpenListCopyTask previous, long elapsedNanos) {
        if (platform != UploadPlatformEnum.QUARK_PAN || previous == null || elapsedNanos <= 0) {
            return "";
        }
        if (state != 1 || previous.state != 1 || totalBytes <= 0 || !totalBytes.equals(previous.totalBytes)
                || previous.quarkFraction() <= 0 || quarkFraction() >= 1 || progress < previous.progress) {
            return "";
        }
        long bytes = Math.round(totalBytes * quarkFraction()) - Math.round(previous.totalBytes * previous.quarkFraction());
        double seconds = elapsedNanos / 1_000_000_000.0;
        return String.format(Locale.ROOT, " speed=%.1fM/s", bytes / (1024.0 * 1024) / seconds);
    }

    /** 最后一小段仍可能未确认，向下截断避免提前显示 100%。 */
    private static String percent(double value) {
        return String.format(Locale.ROOT, "%.2f%%", Math.floor(value * 100) / 100);
    }
}
