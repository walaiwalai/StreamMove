package com.sh.engine.util;

import org.apache.commons.io.FileUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Driver 录制目录的媒体格式约定。 */
public final class RecordingDirectory {
    private RecordingDirectory() {
    }

    private static final String[] SUPPORTED_MEDIA_FORMATS = {"mp4", "m4a", "ts", "mkv", "avi", "mov", "flv", "webm"};

    /** 只列出本层媒体，分片、原片与成片的筛选由各阶段决定。 */
    public static List<File> listRecordedFiles(String directory) {
        return new ArrayList<>(FileUtils.listFiles(new File(directory), SUPPORTED_MEDIA_FORMATS, false));
    }
}
