package com.sh.common.constant;

import java.util.concurrent.Semaphore;

/**
 * 上传平台
 *
 * @Author caiwen
 * @Date 2024 07 07 17 20
 **/
public enum UploadPlatform {
    BILI_CLIENT("BILI_CLIENT", "bilibili客户端"),
    BILI_WEB("BILI_WEB", "bilibili网页", null, 2),
    ALI_DRIVER("ALI_DRIVER", "阿里云盘-api版本"),
    ALI_PAN("ALI_PAN", "阿里云盘-alist版本"),
    BAIDU_PAN("BAIDU_PAN", "百度云盘-alist版本"),
    QUARK_PAN("QUARK_PAN", "夸克云盘-alist版本"),
    UC_PAN("UC_PAN", "UC网盘-alist版本"),
    TIAN_YI_PAN("TIAN_YI_PAN", "天翼网盘-alist版本"),
    ALY_OSS("ALY_OSS", "阿里云oss-alist版本"),
    DOU_YIN_WEB("DOU_YIN_WEB", "抖音网页", "douyin-cookies.json", 1),
    WECHAT_VIDEO_WEB("WECHAT_VIDEO_WEB", "微信视频号网页", "wechat-video-cookies.json", 1),
    MEI_TUAN_VIDEO("MEI_TUAN_VIDEO", "美团视频号", "meituan-cookies.json", 1),
    ;

    private final String type;
    private final String desc;
    private final String accountFileName;
    private final Semaphore uploadSlots;

    UploadPlatform(String type, String desc) {
        this(type, desc, null, 1);
    }

    UploadPlatform(String type, String desc, String accountFileName, int parallelism) {
        this.type = type;
        this.desc = desc;
        this.accountFileName = accountFileName;
        this.uploadSlots = new Semaphore(parallelism, true);
    }

    public String getAccountFileName() {
        return accountFileName;
    }

    /** 网页登录检查与发布共用平台许可，避免同时使用同一浏览器账号。 */
    public Semaphore getUploadSlots() {
        return uploadSlots;
    }

    public String getType() {
        return type;
    }

    public String getDesc() {
        return desc;
    }

    /** 这些平台只接收明确交付的精彩成片，重试时无需保留整场分片。 */
    public static boolean isHighlightOnly(String type) {
        return DOU_YIN_WEB.type.equals(type) || WECHAT_VIDEO_WEB.type.equals(type) || MEI_TUAN_VIDEO.type.equals(type);
    }

    public static UploadPlatform of(String type) {
        for (UploadPlatform value : UploadPlatform.values()) {
            if (value.type.equals(type)) {
                return value;
            }
        }
        return null;
    }
}
