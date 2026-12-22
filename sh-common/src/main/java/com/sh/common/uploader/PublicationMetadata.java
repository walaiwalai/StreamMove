package com.sh.common.uploader;

import com.sh.common.constant.UploadPlatform;
import lombok.Data;
import java.util.List;

/** 平台发布所需的文字和标签，网盘复制不需要这些信息。 */
@Data
public class PublicationMetadata {
    private String title;
    private String desc;
    private List<String> tags;
    private String location;

    /** 网页平台共用标题、简介和标签，只有抖音配置地点。 */
    public static PublicationMetadata forPlatform(String platform, String title, String description,
                                                  List<String> tags, String location) {
        if (!UploadPlatform.isHighlightOnly(platform)) { return null; }
        PublicationMetadata metadata = new PublicationMetadata();
        metadata.setTitle(title);
        metadata.setDesc(description);
        metadata.setTags(tags);
        if (UploadPlatform.DOU_YIN_WEB.getType().equals(platform)) { metadata.setLocation(location); }
        return metadata;
    }
}
