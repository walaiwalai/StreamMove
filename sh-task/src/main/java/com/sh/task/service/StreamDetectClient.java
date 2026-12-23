package com.sh.task.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.sh.common.delivery.HighlightGame;
import com.sh.task.model.GameFrameDetection;
import java.util.Locale;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.sh.common.utils.OkHttpClientUtil;
import com.sh.task.model.OcrTextDetection;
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
public class StreamDetectClient {
    private static final int CAPACITY_WAIT_SECONDS = 30;
    private static final int MAX_GAME_FRAMES = 8;
    private static final int OCR_CONCURRENCY = 2;
    private final Semaphore localCapacity = new Semaphore(OCR_CONCURRENCY);
    @Value("${ocr.server.host}")
    private String host;
    @Value("${ocr.server.port}")
    private String port;
    @Value("${ocr.server.token:}")
    private String token;

    public List<List<OcrTextDetection>> recognizeBatch(List<byte[]> images, List<String> fileNames) {
        if (images.size() != fileNames.size()) { throw new IllegalArgumentException("Image/name count mismatch"); }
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

    /** 只请求战场单位。player 表示自己的英雄，防御塔和普通物体不足以确认对局。 */
    public boolean hasLolChampionOrMinion(byte[] image) {
        String endpoint = "/game/lol/detect?detectHud=false&detectKillFeed=false&detectUnits=true";
        JSONObject result = JSON.parseObject(postImage(endpoint, image, "frame.jpg"));
        JSONObject metadata = result == null ? null : result.getJSONObject("metadata");
        if (metadata == null || !"LOL".equals(metadata.get("game")) || metadata.getIntValue("width") <= 0
                || metadata.getIntValue("height") <= 0 || !(result.get("detectUnits") instanceof JSONArray)) {
            throw new IllegalArgumentException("Invalid LOL scene response");
        }
        for (Object unit : result.getJSONArray("detectUnits")) {
            if (!(unit instanceof JSONObject) || !(((JSONObject) unit).get("label") instanceof String)) {
                throw new IllegalArgumentException("Invalid LOL unit");
            }
            switch (((JSONObject) unit).getString("label")) {
                case "player":
                case "champion":
                case "ally_champion":
                case "enemy_champion":
                case "minion":
                case "ally_minion":
                case "enemy_minion":
                    return true;
                case "tower":
                case "object":
                    break;
                default:
                    throw new IllegalArgumentException("Unknown LOL unit");
            }
        }
        return false;
    }

    /** Task 从原片抽帧后直接调用本机游戏识别接口。 */
    public List<GameFrameDetection> detectFrames(HighlightGame game, List<byte[]> images) {
        if (game == null || images == null || images.isEmpty() || images.size() > MAX_GAME_FRAMES
                || images.stream().anyMatch(image -> image == null || image.length == 0)) {
            throw new IllegalArgumentException("Invalid game frame batch");
        }
        String endpoint = "/game/" + game.name().toLowerCase(Locale.ROOT) + "/detect";
        if (game == HighlightGame.LOL) {
            endpoint += "?detectHealthBars=true";
        }
        List<GameFrameDetection> detections = new ArrayList<>(images.size());
        for (byte[] image : images) {
            if (Thread.currentThread().isInterrupted()) {
                throw new StreamMoveException(ErrorCode.PROCESS_LATER, "Game detection interrupted");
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
            if (!acquired) { throw new StreamMoveException(ErrorCode.PROCESS_LATER, "Local OCR capacity reached"); }
            Request request = new Request.Builder().url("http://" + host + ":" + port + endpoint)
                    .addHeader("Authorization", "Bearer " + token)
                    .post(new MultipartBody.Builder().setType(MultipartBody.FORM)
                            .addFormDataPart("image", fileName, RequestBody.create(MediaType.parse("image/jpeg"), image))
                            .build()).build();
            String response = OkHttpClientUtil.execute(request);
            if (StringUtils.isBlank(response)) {
                throw new StreamMoveException(ErrorCode.HTTP_REQUEST_ERROR, "Empty OCR response");
            }
            return response;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StreamMoveException(ErrorCode.PROCESS_LATER, "Local OCR admission interrupted", interrupted);
        } finally {
            if (acquired) { localCapacity.release(); }
        }
    }
}
