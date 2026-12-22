package com.sh.common.uploader;

import com.sh.common.constant.UploadPlatform;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * @Author caiwen
 * @Date 2025 05 29 23 23
 **/
@Slf4j
@Component
public class TianyiPanUploader extends AbstractNetDiskUploader {
    @Override
    public String getType() {
        return UploadPlatform.TIAN_YI_PAN.getType();
    }
}
