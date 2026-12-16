package com.sh.engine.service.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.ImmutableMap;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.manager.LocalCacheManager;
import com.sh.config.utils.OkHttpClientUtil;
import com.sh.engine.constant.UploadPlatformEnum;
import com.sh.engine.service.NetDiskCopyService;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

import javax.annotation.Resource;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 通过 OpenList 在共享的本地录像挂载与目标网盘间复制，沿用原 alist 配置。 */
@Slf4j
@Component
public class AlistNetDiskCopyServiceImpl implements NetDiskCopyService {
    private static final String ALIST_TOKEN_KEY = "alist_token";
    private static final String LOCAL_MOUNT = "/本地存储";
    private static final long COPY_TIMEOUT_NANOS = TimeUnit.HOURS.toNanos(4);
    private static final Map<UploadPlatformEnum, String> MOUNTS = ImmutableMap.<UploadPlatformEnum, String>builder()
            .put(UploadPlatformEnum.BAIDU_PAN, "/百度网盘")
            .put(UploadPlatformEnum.ALI_PAN, "/阿里云盘")
            .put(UploadPlatformEnum.QUARK_PAN, "/夸克云盘")
            .put(UploadPlatformEnum.UC_PAN, "/UC网盘")
            .put(UploadPlatformEnum.TIAN_YI_PAN, "/天翼云盘")
            .put(UploadPlatformEnum.ALY_OSS, "/阿里云OSS")
            .build();

    @Value("${alist.server.host}")
    private String host;
    @Value("${alist.server.port}")
    private String port;
    @Value("${alist.server.username}")
    private String username;
    @Value("${alist.server.password}")
    private String password;
    @Value("${sh.video-save.path}")
    private String videoSavePath;
    @Resource
    private LocalCacheManager localCacheManager;

    @Override
    public boolean checkBasePathExist(UploadPlatformEnum platform) {
        String mount = MOUNTS.get(platform);
        if (mount == null) {
            return false;
        }
        JSONObject directory = request("fs/get", ImmutableMap.of("path", mount)).getJSONObject("data");
        return directory != null && directory.getBooleanValue("is_dir");
    }

    @Override
    public String copyFileToNetDisk(UploadPlatformEnum platform, File targetFile, String streamerName,
                                    String renameSuffix) {
        long size = targetFile.length();
        Path root = Paths.get(videoSavePath).toAbsolutePath().normalize();
        Path file = targetFile.toPath().toAbsolutePath().normalize();
        if (!targetFile.isFile() || size <= 0 || !file.startsWith(root) || !MOUNTS.containsKey(platform)) {
            throw new StreamerRecordException(ErrorEnum.INVALID_PARAM, "Invalid OpenList upload source: " + file);
        }
        String relative = "/" + root.relativize(file.getParent()).toString().replace(File.separatorChar, '/');
        String destination = destinationDirectory(platform, targetFile, streamerName);
        String name = targetFile.getName();
        int dot = name.lastIndexOf('.');
        String finalName = StringUtils.isBlank(renameSuffix) ? name : (dot > 0 ? name.substring(0, dot) : name) + "." + renameSuffix;
        request("fs/mkdir", ImmutableMap.of("path", destination));
        String taskId = findActiveTask(relative + "/" + name, destination, platform);
        // 已改名但本地未记账时直接复用最终文件，只有原名时只重试改名。
        String remoteName = taskId == null ? findRemoteFile(destination, name, finalName, size) : null;
        if (remoteName == null) {
            if (taskId == null) {
                taskId = startCopy(LOCAL_MOUNT + relative, destination, name);
            }
            waitForCopy(platform, targetFile, taskId, size);
            remoteName = findRemoteFile(destination, name, finalName, size);
        }
        if (name.equals(remoteName) && !name.equals(finalName)) {
            request("fs/rename", ImmutableMap.of("path", destination + "/" + name, "name", finalName));
            remoteName = findRemoteFile(destination, name, finalName, size);
        }
        if (!finalName.equals(remoteName)) {
            throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR,
                    "OpenList file missing: " + destination + "/" + finalName);
        }
        log.info("OpenList upload, platform: {}, file: {}, stage=verified progress=100%", platform, file);
        return finalName;
    }

    /** 目标仍按主播和场次分目录，保证改后缀和已上传文件查询使用同一路径。 */
    private String destinationDirectory(UploadPlatformEnum platform, File file, String streamerName) {
        File recording = file.getAbsoluteFile().getParentFile();
        return MOUNTS.get(platform) + "/" + streamerName + "/" + recording.getName();
    }

    /** 应用重启或上次轮询中断时，按完整源和目标复用任务，不能只匹配 P01.mp4。 */
    private String findActiveTask(String source, String destination, UploadPlatformEnum platform) {
        String mount = MOUNTS.get(platform);
        String expected = "copy [" + LOCAL_MOUNT + "](" + source + ") to [" + mount + "]("
                + destination.substring(mount.length()) + ")";
        JSONArray tasks = request("task/copy/undone", null).getJSONArray("data");
        if (tasks == null) {
            throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR, "Missing OpenList task list");
        }
        for (int i = 0; i < tasks.size(); i++) {
            JSONObject task = tasks.getJSONObject(i);
            if (expected.equals(task.getString("name"))) {
                return requireTaskId(task);
            }
        }
        return null;
    }

    /** 单文件提交，不允许网关覆盖同名文件或将提交成功当作文件已上传。 */
    private String startCopy(String source, String destination, String name) {
        JSONObject result = request("fs/copy", ImmutableMap.of("src_dir", source, "dst_dir", destination,
                "names", Collections.singletonList(name), "overwrite", false)).getJSONObject("data");
        JSONArray tasks = result == null ? null : result.getJSONArray("tasks");
        if (tasks == null || tasks.size() != 1) {
            throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR, "Expected one OpenList copy task for " + name);
        }
        return requireTaskId(tasks.getJSONObject(0));
    }

    /** 没有可追踪的任务 ID 时不能确认异步操作。 */
    private String requireTaskId(JSONObject task) {
        String id = task.getString("id");
        if (StringUtils.isBlank(id)) {
            throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR, "Missing OpenList copy task ID");
        }
        return id;
    }

    /** 复用原上传线程和四小时上限。请求异常时交由下一轮调度按路径找回任务。 */
    private void waitForCopy(UploadPlatformEnum platform, File file, String taskId, long size) {
        long start = System.nanoTime();
        String query = "?tid=" + UriUtils.encodeQueryParam(taskId, StandardCharsets.UTF_8);
        String totalSize = String.format(Locale.ROOT, "%.2fM", size / (1024.0 * 1024));
        OpenListCopyTask previous = null;
        long previousTime = start;
        while (System.nanoTime() - start < COPY_TIMEOUT_NANOS) {
            JSONObject response = request("task/copy/info" + query, Collections.emptyMap());
            OpenListCopyTask task = response.getObject("data", OpenListCopyTask.class);
            if (task == null) {
                throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR, "Missing OpenList task: " + taskId);
            }
            task.validate(taskId, size);
            long now = System.nanoTime();
            String progress = task.describe(platform) + task.speed(platform, previous, now - previousTime);
            log.info("OpenList upload, platform: {}, file: {}, progress: {}, totalSize: {}",
                    platform, file.getAbsolutePath(), progress, totalSize);
            previous = task;
            previousTime = now;
            if (task.succeeded()) {
                return;
            }
            try {
                TimeUnit.SECONDS.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR, "OpenList wait interrupted: " + taskId, e);
            }
        }
        request("task/copy/cancel" + query, Collections.emptyMap());
        throw new StreamerRecordException(ErrorEnum.CMD_EXECUTE_TIMEOUT, "OpenList copy timed out: " + taskId);
    }

    /** 强制刷新目录并优先核对最终文件名。文件不存在时返回 null，同名异大小时拒绝覆盖。 */
    private String findRemoteFile(String directory, String name, String finalName, long size) {
        JSONObject listing = request("fs/list", ImmutableMap.of("path", directory, "refresh", true,
                "page", 1, "per_page", 0)).getJSONObject("data");
        JSONArray files = listing == null ? null : listing.getJSONArray("content");
        if (listing == null || listing.getInteger("total") == null
                || listing.getIntValue("total") != (files == null ? 0 : files.size())) {
            throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR, "Incomplete OpenList listing for " + directory);
        }
        JSONObject match = null;
        for (int i = 0; files != null && i < files.size(); i++) {
            JSONObject entry = files.getJSONObject(i);
            String filename = entry.getString("name");
            if (finalName.equals(filename)) {
                match = entry;
                break;
            }
            if (name.equals(filename)) {
                match = entry;
            }
        }
        if (match == null) { return null; }
        if (!Boolean.FALSE.equals(match.getBoolean("is_dir")) || match.getLongValue("size") != size) {
            throw new StreamerRecordException(ErrorEnum.POST_WORK_ERROR,
                    "OpenList file conflict: " + directory + "/" + match.getString("name") + ", expected bytes=" + size);
        }
        return match.getString("name");
    }

    /** OpenList 用 HTTP 200 携带业务状态码。只有明确拒绝登录态时才重新鉴权一次。 */
    private JSONObject request(String endpoint, Map<String, ?> params) {
        Request.Builder builder = new Request.Builder().url("http://" + host + ":" + port + "/api/" + endpoint);
        if (params != null) {
            builder.post(RequestBody.create(MediaType.parse("application/json"), JSON.toJSONString(params)));
        }
        for (int attempt = 0; ; attempt++) {
            String token = localCacheManager.get(ALIST_TOKEN_KEY);
            if (StringUtils.isBlank(token)) {
                token = login();
            }
            Request request = builder.header("Authorization", token).build();
            JSONObject response = JSON.parseObject(OkHttpClientUtil.execute(request));
            int code = response == null ? -1 : response.getIntValue("code");
            if (code == 200) {
                return response;
            }
            if (code != 401 || attempt != 0) {
                throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR,
                        "OpenList request failed, endpoint=" + endpoint + ", code=" + code);
            }
            localCacheManager.delete(ALIST_TOKEN_KEY);
        }
    }

    /** 使用已有网关账号，缺少令牌时不写缓存。 */
    private String login() {
        Map<String, String> params = ImmutableMap.of("username", username, "password", password);
        Request request = new Request.Builder().url("http://" + host + ":" + port + "/api/auth/login")
                .post(RequestBody.create(MediaType.parse("application/json"), JSON.toJSONString(params))).build();
        JSONObject response = JSON.parseObject(OkHttpClientUtil.execute(request));
        JSONObject result = response == null ? null : response.getJSONObject("data");
        if (response == null || response.getIntValue("code") != 200 || result == null
                || StringUtils.isBlank(result.getString("token"))) {
            throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR, "OpenList login failed");
        }
        String token = result.getString("token");
        localCacheManager.set(ALIST_TOKEN_KEY, token, 47, TimeUnit.HOURS);
        return token;
    }
}
