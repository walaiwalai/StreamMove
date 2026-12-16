package com.sh.engine.task.highlight;

import com.sh.config.utils.FileStoreUtil;
import com.sh.config.configuration.DriverMode;
import com.sh.engine.service.OssUploadService;
import com.sh.engine.task.highlight.HighlightJob.Asset;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** driver 负责候选对象命名、任务引用和临时授权，存储操作复用当前环境的 OSS 服务。 */
@Component
@DriverMode
public class CandidateObjectStore {
    @Resource
    private OssUploadService oss;

    /** 重试使用同一对象名，只有远端内容与本地一致才生成任务引用。 */
    public Asset upload(String jobId, File file) throws IOException {
        Asset asset = new Asset();
        asset.setKey("candidates/" + jobId + "/" + file.getName());
        asset.setFilename(file.getName());
        asset.setBytes(file.length());
        asset.setSha256(FileStoreUtil.sha256(file));
        asset.validate(jobId);
        asset.setVersionId(oss.putImmutable(file, asset.getKey(), asset.getSha256()));
        return asset;
    }

    /** 同一批临时地址共用一天的接管窗口，续签只更新授权。 */
    public void authorize(List<Asset> assets) {
        Date expiration = new Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1));
        for (Asset asset : assets) {
            asset.setDownloadUrl(oss.signDownload(asset.getKey(), asset.getVersionId(), expiration));
            asset.setDownloadExpiresAt(expiration.getTime());
            asset.validateDownload();
        }
    }

    /** 只删除接管确认中已校验的对象与版本，任一失败保留整条回执重试。 */
    public void delete(List<Asset> assets) throws IOException {
        for (Asset asset : assets) {
            oss.deleteAndVerify(asset.getKey(), asset.getVersionId());
        }
    }
}
