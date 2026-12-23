package com.sh.task.media;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.common.media.MediaCmd;

import java.io.File;
import java.io.IOException;

/** Task 按用途查询 ffprobe，只读取需要的外部元数据。 */
public final class VideoProbeCmd {
    private VideoProbeCmd() {}

    /** SEI 定位需要容器起点和 H.264 的 NAL 长度字段。 */
    public static JSONObject clockMetadata(File video) throws IOException, InterruptedException {
        return probe(video, "format=duration,start_time:stream=codec_type,codec_name,nal_length_size");
    }

    /** 返回首路视频的逐包索引，供时钟分析按字节位置读取关键帧。 */
    public static String packetIndex(File video) throws IOException, InterruptedException {
        return MediaCmd.command("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_packets",
                "-show_entries", "packet=pts_time,pos,size,flags", "-of", "compact=p=0:nk=0", video.getAbsolutePath());
    }

    /** 校验成片时同时检查容器与各音视频轨的时长。 */
    public static JSONObject clipMetadata(File video) throws IOException, InterruptedException {
        return probe(video, "format=duration:stream=codec_type,width,height,duration");
    }

    /** 只读取成片标题和对应的格式标记。 */
    public static JSONObject titleMetadata(File video) throws IOException, InterruptedException {
        return probe(video, "format_tags=title,comment");
    }

    /** 完整解码并在首个解码错误处失败，不写出新文件。 */
    public static void verifyDecoding(File video) throws IOException, InterruptedException {
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", video.toString(), "-f", "null", "-");
    }

    /** 解析 ffprobe 选定字段的 JSON 响应。 */
    private static JSONObject probe(File video, String fields) throws IOException, InterruptedException {
        return JSON.parseObject(MediaCmd.command("ffprobe", "-v", "error", "-show_entries", fields,
                "-of", "json", video.getAbsolutePath()));
    }
}
