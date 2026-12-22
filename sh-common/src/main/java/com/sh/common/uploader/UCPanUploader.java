package com.sh.common.uploader;

import com.sh.common.constant.UploadPlatform;
import org.springframework.stereotype.Component;


/**
 * @Author caiwen
 * @Date 2025 03 16 16 41
 **/
@Component
public class UCPanUploader extends AbstractNetDiskUploader {
    @Override
    public String getType() {
        return UploadPlatform.UC_PAN.getType();
    }
}
