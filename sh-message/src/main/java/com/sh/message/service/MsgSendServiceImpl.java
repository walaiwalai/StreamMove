package com.sh.message.service;

import com.alibaba.fastjson.JSON;
import com.google.common.collect.Maps;
import com.sh.config.utils.OkHttpClientUtil;
import com.sh.config.utils.PictureFileUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.Collections;
import java.util.Map;

/**
 * @Author caiwen
 * @Date 2023 12 24 22 44
 **/
@Component
@Slf4j
public class MsgSendServiceImpl implements MsgSendService {
    private static final String WECOM_WEBHOOK_URL = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=";

    @Value("${wecom.webhook.secret:}")
    private String weComSecret;

    @Override
    public void sendText(String message) {
        if (StringUtils.isBlank(weComSecret)) { return; }
        send("text", Collections.singletonMap("content", message));
    }

    @Override
    public void sendImage(File imageFile) {
        if (StringUtils.isBlank(weComSecret)) { return; }
        Map<String, String> image = Maps.newHashMap();
        image.put("base64", PictureFileUtil.fileToBase64(imageFile));
        image.put("md5", PictureFileUtil.calculateFileMD5(imageFile));
        send("image", image);
    }

    /** 文本和图片使用同一机器人协议，日志不包含地址、消息正文或登录图片。 */
    private void send(String type, Map<String, String> content) {
        Map<String, Object> payload = Maps.newHashMap();
        payload.put("msgtype", type);
        payload.put(type, content);
        RequestBody body = RequestBody.create(MediaType.parse("application/json"), JSON.toJSONString(payload));
        Request request = new Request.Builder().url(WECOM_WEBHOOK_URL + weComSecret).post(body).build();
        try {
            OkHttpClientUtil.execute(request);
        } catch (RuntimeException error) {
            log.error("WeCom notification failed, type: {}, errorType: {}", type, error.getClass().getName());
        }
    }
}
