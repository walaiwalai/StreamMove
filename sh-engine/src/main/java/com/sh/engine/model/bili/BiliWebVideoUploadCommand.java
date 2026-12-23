package com.sh.engine.model.bili;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.URLUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import com.sh.common.utils.OkHttpClientUtil;
import com.sh.common.utils.VideoFileUtil;
import com.sh.engine.constant.RecordConstant;
import com.sh.common.uploader.UploadedVideo;
import lombok.extern.slf4j.Slf4j;
import com.sh.common.delivery.UposUrl;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * B站单个视频上传命令
 */
@Slf4j
public class BiliWebVideoUploadCommand {
    private static final int UPLOAD_THREADS = Runtime.getRuntime().availableProcessors() * 2;
    private static final ThreadPoolExecutor UPLOAD_POOL = new ThreadPoolExecutor(
            UPLOAD_THREADS, UPLOAD_THREADS, 600, TimeUnit.SECONDS, new ArrayBlockingQueue<>(40960),
            new ThreadFactoryBuilder().setNameFormat("upload-thread-%d").build(), new ThreadPoolExecutor.CallerRunsPolicy());
    private static final int CHUNK_WAIT_MINUTES = 10;
    public static final int CHUNK_RETRY = 3;
    public static final int CHUNK_RETRY_DELAY = 500;

    private final File videoFile;
    private final String uploadCookie;

    private final BiliWebPreUploadParams biliWebPreUploadParams;

    /** 正式稿件上传沿用账号配置。 */
    public BiliWebVideoUploadCommand(File videoFile, String cookies) {
        this(videoFile, cookies, cookies);
    }

    /** 整场交付使用投稿账号，分片和合片只带本次上传授权。 */
    public static BiliWebVideoUploadCommand forDelivery(File file, String cookies) {
        return new BiliWebVideoUploadCommand(file, cookies, null);
    }

    private BiliWebVideoUploadCommand(File videoFile, String cookies, String uploadCookie) {
        this.videoFile = videoFile;
        this.uploadCookie = uploadCookie;

        biliWebPreUploadParams = fetchPreUploadInfo(cookies);
        if (biliWebPreUploadParams != null && Integer.valueOf(1).equals(biliWebPreUploadParams.getOk())) {
            String upUrl = "https:" + biliWebPreUploadParams.getEndpoint()
                    + biliWebPreUploadParams.getUposUri().split("upos:/")[1];
            UposUrl.validate(upUrl);
            if (biliWebPreUploadParams.getChunkSize() == null || biliWebPreUploadParams.getChunkSize() <= 0
                    || biliWebPreUploadParams.getAuth() == null || biliWebPreUploadParams.getAuth().trim().isEmpty()) {
                throw new StreamMoveException(ErrorCode.PRE_UPLOAD_ERROR);
            }
            biliWebPreUploadParams.setUploadUrl(upUrl);
            String upId = fetchUploadId();
            if (upId == null || upId.trim().isEmpty()) { throw new StreamMoveException(ErrorCode.PRE_UPLOAD_ERROR); }
            biliWebPreUploadParams.setUploadId(upId);
        } else {
            throw new StreamMoveException(ErrorCode.PRE_UPLOAD_ERROR);
        }
    }

    /** 同一文件合片成功后，调用方只取对象地址和临时授权，不传递登录信息。 */
    public String uploadUrl() {
        return biliWebPreUploadParams.getUploadUrl();
    }

    /** 只供 Task 下载已合片的原片，不记录到本地元数据。 */
    public String uploadAuthorization() {
        return biliWebPreUploadParams.getAuth();
    }

    /**
     * 获取上传视频
     * @return 上传的视频
     */
    public UploadedVideo upload() throws InterruptedException {
        long fileSize = FileUtil.size(videoFile);
        String videoName = videoFile.getName();
        int chunkSize = biliWebPreUploadParams.getChunkSize();
        int partCount = (int) Math.ceil(fileSize * 1.0 / biliWebPreUploadParams.getChunkSize());
        log.info("video size is {}M, seg {} parts to upload", fileSize / 1024 / 1024, partCount);
        List<CompletableFuture<Boolean>> futures = new ArrayList<>();
        for (int i = 0; i < partCount; i++) {
            long curChunkStart = (long) i * chunkSize;
            long curChunkSize = (i + 1 == partCount) ? (fileSize - curChunkStart) : chunkSize;
            long curChunkEnd = curChunkStart + curChunkSize;
            int finalI = i;
            CompletableFuture<Boolean> future = CompletableFuture.supplyAsync(() -> {
                        String chunkUploadUrl = RecordConstant.BILI_VIDEO_CHUNK_UPLOAD_URL
                                .replace("{uploadUrl}", biliWebPreUploadParams.getUploadUrl())
                                .replace("{partNumber}", String.valueOf(finalI + 1))
                                .replace("{uploadId}", biliWebPreUploadParams.getUploadId())
                                .replace("{chunk}", String.valueOf(finalI))
                                .replace("{chunks}", String.valueOf(partCount))
                                .replace("{size}", String.valueOf(curChunkSize))
                                .replace("{start}", String.valueOf(curChunkStart))
                                .replace("{end}", String.valueOf(curChunkEnd))
                                .replace("{total}", String.valueOf(fileSize));
                        return uploadChunk(chunkUploadUrl, finalI, partCount, (int) curChunkSize, curChunkStart);
                    }, UPLOAD_POOL);
            futures.add(future);
        }

        List<Integer> completedPartNumbers = awaitParts(futures);
        if (completedPartNumbers.size() != partCount) { return null; }

        String finishUrl = String.format(RecordConstant.BILI_CHUNK_UPLOAD_FINISH_URL,
                biliWebPreUploadParams.getUploadUrl(), URLUtil.encode(videoName),
                biliWebPreUploadParams.getUploadId(), biliWebPreUploadParams.getBizId());
        if (!finishChunks(finishUrl, completedPartNumbers)) { return null; }
        String uposUri = biliWebPreUploadParams.getUposUri();
        String name = uposUri.substring(uposUri.lastIndexOf('/') + 1);
        return new UploadedVideo(name.replaceFirst("\\.mp4$", ""), videoFile.getAbsolutePath());
    }

    /** 所有分片成功后才能合片，异常或中断时取消未开始的分片。 */
    private List<Integer> awaitParts(List<CompletableFuture<Boolean>> futures) throws InterruptedException {
        List<Integer> completedPartNumbers = new ArrayList<>();
        for (int index = 0; index < futures.size(); index++) {
            try {
                if (!futures.get(index).get(CHUNK_WAIT_MINUTES, TimeUnit.MINUTES)) { return Collections.emptyList(); }
                completedPartNumbers.add(index + 1);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw error;
            } catch (ExecutionException | TimeoutException error) {
                throw new StreamMoveException(ErrorCode.UPLOAD_CHUNK_ERROR, "Bilibili chunk failed", error);
            } finally {
                if (completedPartNumbers.size() != index + 1) {
                    futures.forEach(part -> part.cancel(true));
                }
            }
        }

        return completedPartNumbers;
    }

    /** 仅原有正式上传路径保留账号 Cookie。 */
    private Request.Builder uploadRequest(String url) {
        Request.Builder builder = new Request.Builder().url(url);
        if (uploadCookie != null) { builder.header("Cookie", uploadCookie); }
        return builder;
    }

    /**
     * 上传分片
     *
     * @param uploadUrl
     * @param chunkNo
     * @param totalChunks
     * @param curChunkSize
     * @param curChunkStart
     * @return
     */
    private boolean uploadChunk(String uploadUrl, Integer chunkNo, Integer totalChunks,
                                Integer curChunkSize, Long curChunkStart) {
        int chunkShowNo = chunkNo + 1;
        long startTime = System.currentTimeMillis();

        byte[] bytes;
        try {
            bytes = VideoFileUtil.fetchBlock(videoFile, curChunkStart, curChunkSize);
        } catch (IOException e) {
            log.error("fetch chunk error, file: {}, chunkNo: {}, start: {}, curSize: {}", videoFile.getAbsolutePath(),
                    chunkShowNo, curChunkStart, curChunkSize, e);
            return false;
        }

        RequestBody chunkRequestBody = RequestBody
                .create(MediaType.parse("application/octet-stream"), bytes);
        Request request = uploadRequest(uploadUrl)
                .addHeader("Accept", "*/*")
                .addHeader("Accept-Encoding", "gzip, deflate, br, zstd")
                .addHeader("user-agent", "Mozilla/5.0 (Windows NT 10.0; WOW64) Chrome/63.0.3239.132 Safari/537.36")
                .addHeader("origin", "https://member.bilibili.com")
                .addHeader("referer", "https://member.bilibili.com/platform/upload/video/frame")
                .addHeader("sec-fetch-mode", "cors")
                .addHeader("sec-fetch-site", "cross-site")
                .addHeader("x-upos-auth", biliWebPreUploadParams.getAuth())
                .put(chunkRequestBody)
                .build();

        String path = videoFile.getAbsolutePath();
        for (int i = 0; i < CHUNK_RETRY; i++) {
            try {
                if (i > 0) {
                    Thread.sleep(CHUNK_RETRY_DELAY);
                }
                OkHttpClientUtil.executeWithoutRedirects(request);
                log.info("chunk upload success, file: {}, progress: {}/{}, time cost: {}ms.", path, chunkShowNo, totalChunks,
                        (System.currentTimeMillis() - startTime));
                return true;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return false;
            } catch (RuntimeException error) {
                log.warn("Chunk upload failed, part: {}, attempt: {}, errorType: {}", chunkShowNo, i + 1, error.getClass().getName());
            }
        }
        return false;
    }

    /**
     * 提交分片
     * @param finishUrl
     * @param completedPartNumbers
     * @return
     */
    private boolean finishChunks(String finishUrl, List<Integer> completedPartNumbers) {
        List<Map<String, Object>> parts = Lists.newArrayList();
        // 这个的顺序是实际上传的顺序
        for (Integer partNumber : completedPartNumbers) {
            Map<String, Object> map = new HashMap<>();
            map.put("partNumber", partNumber);
            map.put("eTag", "etag");
            parts.add(map);
        }
        JSONObject params = new JSONObject();
        params.put("parts", parts);

        MediaType mediaType = MediaType.parse("application/json");
        RequestBody requestBody = RequestBody.create(mediaType, JSON.toJSONString(params));
        Request request = uploadRequest(finishUrl)
                .addHeader("Accept", "*/*")
                .addHeader("Accept-Encoding", "deflate")
                .addHeader("content-type", "application/octet-stream")
                .addHeader("user-agent", "Mozilla/5.0 (Windows NT 10.0; WOW64) Chrome/63.0.3239.132 Safari/537.36")
                .addHeader("origin", "https://member.bilibili.com")
                .addHeader("referer", "https://member.bilibili.com/platform/upload/video/frame")
                .addHeader("sec-fetch-mode", "cors")
                .addHeader("sec-fetch-site", "cross-site")
                .addHeader("x-upos-auth", biliWebPreUploadParams.getAuth())
                .post(requestBody)
                .build();

        String resp = OkHttpClientUtil.executeWithoutRedirects(request);
        return Objects.equals(JSON.parseObject(resp).getString("OK"), "1");
    }

    private BiliWebPreUploadParams fetchPreUploadInfo(String cookies) {
        String preUploadUrl = RecordConstant.BILI_WEB_PRE_UPLOAD_URL
                .replace("{name}", videoFile.getName())
                .replace("{size}", String.valueOf(FileUtil.size(videoFile)));
        Request request = new Request.Builder()
                .url(preUploadUrl)
                .addHeader("Accept", "*/*")
                .addHeader("Accept-Encoding", "deflate")
                .addHeader("Cookie", cookies)
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; WOW64) Chrome/63.0.3239.132 Safari/537.36")
                .build();
        String resp = OkHttpClientUtil.executeWithoutRedirects(request);
        return JSON.parseObject(resp, BiliWebPreUploadParams.class);
    }

    /**
     * 获取视频上传的id
     */
    private String fetchUploadId() {
        String url = biliWebPreUploadParams.getUploadUrl()
                + "?uploads&output=json&biz_id=" + biliWebPreUploadParams.getBizId()
                + "&filesize=" + FileUtil.size(videoFile)
                + "&profile=ugcfx%2Fbup&partsize=" + biliWebPreUploadParams.getChunkSize();
        Request request = new Request.Builder()
                .url(url)
                .addHeader("Accept", "*/*")
                .addHeader("Accept-Encoding", "deflate")
                .addHeader("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8,en-GB;q=0.7,en-US;q=0.6,ja;q=0.5")
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; WOW64) Chrome/63.0.3239.132 Safari/537.36")
                .addHeader("Origin", "https://member.bilibili.com")
                .addHeader("Referer", "https://member.bilibili.com/platform/upload/video/frame")
                .addHeader("X-Upos-Auth", biliWebPreUploadParams.getAuth())
                .post(RequestBody.create(MediaType.parse("application/json"), ""))
                .build();

        String resp = OkHttpClientUtil.executeWithoutRedirects(request);
        return JSON.parseObject(resp).getString("upload_id");
    }

}
