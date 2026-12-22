package com.sh.common.delivery;

import com.sh.common.constant.UploadPlatform;
import lombok.Data;
import java.util.*;

/** 发布输入快照，不携带数据库模型、Cookie 或机器路径。 */
@Data
public class PublicationPlan {
    private List<String> platforms = new ArrayList<>();
    private int failedUploadHours = 24;
    private String description;
    private List<String> tags = new ArrayList<>();
    private String location;
    private String renameSuffix;

    /** B 站整场与精彩目标严格分离；空目标允许只产出本地交付视频。 */
    public void validate() {
        if (platforms == null || failedUploadHours <= 0 || tags == null) {
            throw new IllegalArgumentException("Invalid publication snapshot");
        }
        for (String platform : platforms) {
            UploadPlatform type = UploadPlatform.of(platform);
            if (type == null || type == UploadPlatform.ALI_DRIVER || type == UploadPlatform.BILI_WEB || type == UploadPlatform.BILI_CLIENT) {
                throw new IllegalArgumentException("Unsupported highlight destination: " + platform);
            }
        }
        if (new HashSet<>(platforms).size() != platforms.size()) {
            throw new IllegalArgumentException("Duplicate publication destination");
        }
    }
}
