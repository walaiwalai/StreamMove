package com.sh.engine.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.sh.config.utils.EnvUtil;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.GameFrameDetection;
import com.sh.engine.task.ComputeTasks;
import java.util.Locale;
import com.sh.engine.task.TaskType;
import javax.annotation.Resource;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.utils.OkHttpClientUtil;
import com.sh.engine.model.highlight.core.OcrTextDetection;
import okhttp3.*;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** 统一使用本地 stream-detect 的鉴权、容量限制和图片上传协议。 */
@Service
public class OcrService {
    private static final int CAPACITY_WAIT_SECONDS = 30;
    private final Semaphore localCapacity = new Semaphore(TaskType.OCR.getThreads());
    @Resource private ComputeTasks computeTasks;
    @Value("${ocr.server.host}")
    private String host;
    @Value("${ocr.server.port}")
    private String port;
    @Value("${ocr.server.token:}")
    private String token;

    public List<List<OcrTextDetection>> recognizeBatch(List<byte[]> images, List<String> fileNames) {
        if (images.size() != fileNames.size()) { throw new IllegalArgumentException("Image/name count mismatch"); }
        if (!EnvUtil.isTaskMode()) { return computeTasks.recognizeBatch(images, fileNames); }
        List<List<OcrTextDetection>> result = new ArrayList<>();
        for (int index = 0; index < images.size(); index++) {
            result.add(recognize(images.get(index), fileNames.get(index)));
        }
        return result;
    }

    public List<OcrTextDetection> recognize(byte[] image, String fileName) {
        if (image == null || image.length == 0 || StringUtils.isBlank(fileName)) {
            return Collections.emptyList();
        }
        if (!EnvUtil.isTaskMode()) {
            return computeTasks.recognize(image, fileName);
        }
        String response = postImage("/ocrDet", image, fileName);
        JSONArray detections = JSON.parseArray(response);
        if (detections == null) { throw new IllegalStateException("Missing OCR detections"); }
        List<OcrTextDetection> result = new ArrayList<>();
        for (Object value : detections) {
            if (!(value instanceof JSONObject)) { throw new IllegalStateException("Invalid OCR detection"); }
            JSONObject detection = (JSONObject) value;
            if (!(detection.get("text") instanceof String) || !(detection.get("score") instanceof Number)
                    || !Float.isFinite(detection.getFloatValue("score"))) {
                throw new IllegalStateException("Invalid OCR text or score");
            }
            JSONArray boxes = detection.getJSONArray("boxes");
            result.add(new OcrTextDetection(detection.getString("text"), detection.getFloatValue("score"),
                    boxes == null ? Collections.emptyList() : boxes.toJavaList(Integer.class)));
        }
        return result;
    }

    /** Driver 只提交完整帧字节，task 在本机调用对应游戏接口。 */
    public List<GameFrameDetection> detectFrames(HighlightGame game, List<byte[]> images) {
        if (game == null || images == null || images.isEmpty() || images.size() > ComputeTasks.OCR_BATCH_SIZE
                || images.stream().anyMatch(image -> image == null || image.length == 0)) {
            throw new IllegalArgumentException("Invalid game frame batch");
        }
        if (!EnvUtil.isTaskMode()) {
            return computeTasks.detectFrames(game, images);
        }
        String endpoint = "/game/" + game.name().toLowerCase(Locale.ROOT) + "/detect";
        if (game == HighlightGame.LOL) {
            endpoint += "?detectHealthBars=true";
        }
        List<GameFrameDetection> detections = new ArrayList<>(images.size());
        for (byte[] image : images) {
            if (Thread.currentThread().isInterrupted()) {
                throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Game detection interrupted");
            }
            detections.add(GameFrameDetection.parse(game, postImage(endpoint, image, "frame.jpg")));
        }
        return detections;
    }

    /** 共享本机 OCR 实例池的并发额度，异常时也要释放。 */
    private String postImage(String endpoint, byte[] image, String fileName) {
        boolean acquired = false;
        try {
            acquired = localCapacity.tryAcquire(CAPACITY_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!acquired) { throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Local OCR capacity reached"); }
            Request request = new Request.Builder().url("http://" + host + ":" + port + endpoint)
                    .addHeader("Authorization", "Bearer " + token)
                    .post(new MultipartBody.Builder().setType(MultipartBody.FORM)
                            .addFormDataPart("image", fileName, RequestBody.create(MediaType.parse("image/jpeg"), image))
                            .build()).build();
            String response = OkHttpClientUtil.execute(request);
            if (StringUtils.isBlank(response)) {
                throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR, "Empty OCR response");
            }
            return response;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StreamerRecordException(ErrorEnum.PROCESS_LATER, "Local OCR admission interrupted", interrupted);
        } finally {
            if (acquired) { localCapacity.release(); }
        }
    }
}
