package com.sh.config.utils;

import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class OkHttpClientUtil {
    private static final OkHttpClient CLIENT = new OkHttpClient().newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(40, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient NO_REDIRECT = CLIENT.newBuilder()
            .followRedirects(false).followSslRedirects(false).build();

    /** 禁止带敏感请求头的上传被重定向到其他地址。 */
    public static String executeWithoutRedirects(Request request) {
        return execute(NO_REDIRECT, request);
    }

    /** 非成功响应只上报状态码，避免将服务端回显的输入或凭据写入日志。 */
    public static String execute(Request request) {
        return execute(CLIENT, request);
    }

    /** 两种跳转策略共用响应关闭与错误脱敏逻辑。 */
    private static String execute(OkHttpClient client, Request request) {
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR, "HTTP status " + response.code());
            }
            return response.body().string();
        } catch (IOException error) {
            throw new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR, "HTTP request failed", error);
        }
    }
}
