package com.sh.common.uploader;

import com.sh.common.constant.UploadPlatform;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 百度云盘上传
 *
 * @Author : caiwen
 * @Date: 2025/1/29
 */
@Slf4j
@Component
public class BaiduPanUploader extends AbstractNetDiskUploader {
    @Override
    public String getType() {
        return UploadPlatform.BAIDU_PAN.getType();
    }
}
