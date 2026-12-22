package com.sh.common.delivery;

import okhttp3.HttpUrl;

/** 上传和下载使用同一套 UPOS 对象地址校验。 */
public final class UposUrl {
    private UposUrl() {
    }

    /** 只允许平台分配的 HTTPS 对象地址，避免授权被带往外域。 */
    public static void validate(String address) {
        HttpUrl url = HttpUrl.parse(address == null ? "" : address);
        if (url == null || !url.isHttps() || url.port() != 443 || !url.host().matches("upos-[a-z0-9-]+\\.bilivideo\\.com")
                || !url.username().isEmpty() || !url.password().isEmpty() || url.query() != null || url.fragment() != null
                || url.encodedPath().equals("/")) {
            throw new IllegalArgumentException("Invalid Bilibili upload address");
        }
    }
}
