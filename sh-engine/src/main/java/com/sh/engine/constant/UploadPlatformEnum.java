package com.sh.engine.constant;

/**
 * 上传平台
 *
 * @Author caiwen
 * @Date 2024 07 07 17 20
 **/
public enum UploadPlatformEnum {
    BILI_CLIENT("BILI_CLIENT", "bilibili客户端"),
    BILI_WEB("BILI_WEB", "bilibili网页"),
    ALI_DRIVER("ALI_DRIVER", "阿里云盘-api版本"),
    ALI_PAN("ALI_PAN", "阿里云盘-alist版本"),
    BAIDU_PAN("BAIDU_PAN", "百度云盘-alist版本"),
    QUARK_PAN("QUARK_PAN", "夸克云盘-alist版本"),
    UC_PAN("UC_PAN", "UC网盘-alist版本"),
    TIAN_YI_PAN("TIAN_YI_PAN", "天翼网盘-alist版本"),
    ALY_OSS("ALY_OSS", "阿里云oss-alist版本"),
    DOU_YIN_WEB("DOU_YIN_WEB", "抖音网页"),
    WECHAT_VIDEO_WEB("WECHAT_VIDEO_WEB", "微信视频号网页"),
    MEI_TUAN_VIDEO("MEI_TUAN_VIDEO", "美团视频号"),
    ;

    String type;
    String desc;

    UploadPlatformEnum(String type, String desc) {
        this.type = type;
        this.desc = desc;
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

    public static UploadPlatformEnum of(String type) {
        for (UploadPlatformEnum value : UploadPlatformEnum.values()) {
            if (value.type.equals(type)) {
                return value;
            }
        }
        return null;
    }
}
