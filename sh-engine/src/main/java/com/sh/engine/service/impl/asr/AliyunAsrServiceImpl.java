package com.sh.engine.service.impl.asr;

import com.alibaba.dashscope.audio.asr.transcription.*;
import com.alibaba.dashscope.common.TaskStatus;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sh.config.utils.OkHttpClientUtil;
import com.sh.engine.model.asr.AsrSegment;
import com.sh.config.utils.EnvUtil;
import com.sh.engine.task.ComputeTasks;
import com.sh.engine.service.AsrService;
import com.sh.engine.service.OssUploadService;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import javax.annotation.Resource;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Alibaba Cloud DashScope ASR (Fun-ASR) implementation.
 * <p>
 * Uses the DashScope SDK for recorded speech recognition.
 * <p>
 * Configuration properties:
 * <ul>
 *   <li>asr.aliyun.api-key - DashScope API Key</li>
 *   <li>asr.aliyun.model - Model name (default: fun-asr)</li>
 * </ul>
 *
 * @Author : caiwen
 * @Date: 2026/2/19
 * @see <a href="https://help.aliyun.com/zh/model-studio/fun-asr-recorded-speech-recognition-java-sdk">Fun-ASR Java SDK</a>
 */
@Service
@Slf4j
@ConditionalOnProperty(name = "asr.provider", havingValue = "aliyun", matchIfMissing = true)
public class AliyunAsrServiceImpl implements AsrService {
    private static final int CLOUD_EXTRACTION_TIMEOUT_SECONDS = 300;
    @Resource private ComputeTasks computeTasks;

    @Value("${asr.aliyun.api-key:}")
    private String apiKey;

    @Value("${asr.aliyun.model:}")
    private String model;

    @Resource
    private OssUploadService ossUploadService;

    private final Gson gson = new Gson();

    @Override
    public int extractionTimeoutSeconds() {
        return EnvUtil.isTaskMode() ? CLOUD_EXTRACTION_TIMEOUT_SECONDS : AsrService.super.extractionTimeoutSeconds();
    }

    @Override
    public List<AsrSegment> transcribeAudio(File audio, int offsetSeconds) {
        if (!EnvUtil.isTaskMode()) {
            return computeTasks.transcribeAudio(audio, offsetSeconds);
        }
        if (StringUtils.isAnyBlank(apiKey, model)) {
            throw new UnsupportedOperationException("ASR is not configured");
        }
        if (audio == null || !audio.isFile() || offsetSeconds < 0) {
            throw new IllegalArgumentException("Invalid ASR audio or offset");
        }
        // 每次上传独占一个临时对象，签名或转写失败也只清理本次输入。
        String key = "asr/audio/" + UUID.randomUUID() + "-" + audio.getName();
        try {
            return submitAsrTask(ossUploadService.uploadAndGetUrl(audio, key), offsetSeconds);
        } finally {
            try {
                ossUploadService.delete(key);
            } catch (RuntimeException error) {
                log.warn("Cloud ASR input cleanup failed, key: {}, errorType: {}", key, error.getClass().getName());
            }
        }
    }

    /**
     * Submit ASR task and wait for result
     */
    private List<AsrSegment> submitAsrTask(String audioUrl, int segmentOffsetSeconds) {
        // Build request parameters
        TranscriptionParam param = TranscriptionParam.builder()
                .apiKey(apiKey)
                .model(model)
                .fileUrls(Collections.singletonList(audioUrl))
                .parameter("language_hints", new String[]{"zh", "en"})
                .build();

        Transcription transcription = new Transcription();

        // Submit async task
        TranscriptionResult result = transcription.asyncCall(param);
        String taskId = result.getTaskId();
        log.info("ASR task submitted, taskId: {}", taskId);

        // Wait for task completion (blocking)
        TranscriptionQueryParam queryParam = TranscriptionQueryParam.FromTranscriptionParam(param, taskId);
        result = transcription.wait(queryParam);

        // Parse results
        return parseAsrResult(result, segmentOffsetSeconds);
    }

    /**
     * Parse ASR result from transcription response
     */
    private List<AsrSegment> parseAsrResult(TranscriptionResult result, int segmentOffsetSeconds) {
        List<AsrSegment> segments = new ArrayList<>();
        if (result == null || result.getTaskStatus() != TaskStatus.SUCCEEDED || CollectionUtils.isEmpty(result.getResults())) {
            throw new IllegalStateException("ASR task did not return a successful result");
        }

        for (TranscriptionTaskResult taskResult : result.getResults()) {
            if (taskResult == null || taskResult.getSubTaskStatus() != TaskStatus.SUCCEEDED) {
                throw new IllegalStateException("ASR subtask failed, taskId: " + result.getTaskId());
            }

            String transcriptionUrl = taskResult.getTranscriptionUrl();
            if (StringUtils.isBlank(transcriptionUrl)) {
                throw new IllegalStateException("Missing ASR transcription URL, taskId: " + result.getTaskId());
            }

            // Download and parse transcription JSON
            List<AsrSegment> taskSegments = downloadAndParseTranscription(transcriptionUrl, segmentOffsetSeconds);
            segments.addAll(taskSegments);
        }

        return segments;
    }

    /**
     * Download and parse transcription result JSON
     */
    private List<AsrSegment> downloadAndParseTranscription(String url, int segmentOffsetSeconds) {
        List<AsrSegment> segments = new ArrayList<>();
        Request request = new Request.Builder().url(url).get().build();
        String json = OkHttpClientUtil.execute(request);
        JsonObject jsonResult = gson.fromJson(json, JsonObject.class);

        JsonArray transcripts = jsonResult == null ? null : jsonResult.getAsJsonArray("transcripts");
        if (transcripts == null) {
            throw new IllegalStateException("Missing transcripts in ASR result");
        }

        for (JsonElement transcript : transcripts) {
            JsonObject channel = transcript.getAsJsonObject();
            JsonArray sentences = channel.getAsJsonArray("sentences");
            if (sentences == null || sentences.size() == 0) {
                JsonElement text = channel.get("text");
                // 明确的空分句列表或空转写表示静音；存在文字却无分句时缺失时间依据。
                if (text == null && sentences != null) { continue; }
                if (text != null && text.isJsonPrimitive() && StringUtils.isBlank(text.getAsString())) { continue; }
                throw new IllegalStateException("Missing timestamped ASR sentences");
            }
            for (JsonElement sentence : sentences) {
                JsonObject sentObj = sentence.getAsJsonObject();
                int startMs = timestamp(sentObj.get("begin_time"));
                int endMs = timestamp(sentObj.get("end_time"));
                int endSeconds = (int) Math.ceil(endMs / 1000d);
                if (startMs < 0 || endMs <= startMs || endSeconds > Integer.MAX_VALUE - segmentOffsetSeconds) {
                    throw new IllegalStateException("Invalid ASR sentence timestamps");
                }
                JsonElement text = sentObj.get("text");
                if (text == null || !text.isJsonPrimitive() || !text.getAsJsonPrimitive().isString()) {
                    throw new IllegalStateException("Invalid ASR sentence text");
                }

                segments.add(AsrSegment.builder()
                        .startTime(segmentOffsetSeconds + (startMs / 1000))
                        .endTime(segmentOffsetSeconds + endSeconds)
                        .text(text.getAsString())
                        .build());
            }
        }
        return segments;
    }

    /** 毫秒字段必须能精确表示，Gson 的 getAsInt 会截断小数和溢出的高位。 */
    private int timestamp(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalStateException("Missing ASR sentence timestamp");
        }
        try {
            return value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException error) {
            throw new IllegalStateException("Invalid ASR sentence timestamp", error);
        }
    }
}
