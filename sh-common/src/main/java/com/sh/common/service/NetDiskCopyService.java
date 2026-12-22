package com.sh.common.service;

import com.sh.common.constant.UploadPlatform;

import java.io.File;

/**
 * @Author : caiwen
 * @Date: 2025/1/29
 */
public interface NetDiskCopyService {
    /** 手动刷新配置时清除已缓存的登录令牌。 */
    void clearLogin();

    /**
     * 初始化网盘服务
     *
     * @param platform
     * @return
     */
    boolean checkBasePathExist(UploadPlatform platform);

    /** 拷贝并按需修改后缀，核对远端文件后返回最终文件名，失败或结果未知时抛出异常。 */
    String copyFileToNetDisk(UploadPlatform platform, File targetFile, String streamerName, String renameSuffix);
}
