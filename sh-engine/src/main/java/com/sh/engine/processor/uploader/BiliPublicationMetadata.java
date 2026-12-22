package com.sh.engine.processor.uploader;

import com.sh.common.uploader.PublicationMetadata;

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * @Author : caiwen
 * @Date: 2024/9/30
 */
@EqualsAndHashCode(callSuper = true)
@Data
public class BiliPublicationMetadata extends PublicationMetadata {
    private String dynamic;

    /**
     * 投稿分区
     */
    private Integer tid;

    /**
     * 视频封面url
     */
    private String cover;

    /**
     * 版权类型
     * 1是自制，2是转载
     */
    private Integer copyright;

    /**
     * 视频来源描述
     */
    private String source;
}
