package com.sh.engine.service;

import com.sh.engine.constant.UploadPlatformEnum;

import java.io.File;

/**
 * @Author : caiwen
 * @Date: 2025/1/29
 */
public interface NetDiskCopyService {
    /**
     * 初始化网盘服务
     *
     * @param platform
     * @return
     */
    boolean checkBasePathExist(UploadPlatformEnum platform);

    /** 拷贝并按需修改后缀，核对远端文件后返回最终文件名，失败或结果未知时抛出异常。 */
    String copyFileToNetDisk(UploadPlatformEnum platform, File targetFile, String streamerName, String renameSuffix);
}
