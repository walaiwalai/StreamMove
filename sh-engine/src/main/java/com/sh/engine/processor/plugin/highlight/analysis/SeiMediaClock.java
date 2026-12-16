package com.sh.engine.processor.plugin.highlight.analysis;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.engine.model.ffmpeg.MediaCmd;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 从视频真实编码包提取绝对时钟，避免用目录日期猜测首帧。 */
@Component
@Slf4j
public class SeiMediaClock {
    private static final double MAX_CLOCK_DRIFT_SECONDS = 1;
    private static final int EDGE_EXTRAPOLATION_SECONDS = 3;
    @Getter
    @AllArgsConstructor
    public static class Anchor {
        private final double pts;
        private final long wallMillis;
    }

    @Getter
    public static class Source {
        private final File video;
        private final double duration;
        private final double origin;
        private final List<Anchor> anchors;

        /** 锚点按媒体 PTS 保存；墙钟允许跳变，不要求整场使用一条连续时间轴。 */
        public Source(File video, double duration, double origin, List<Anchor> anchors) {
            if (video == null || !Double.isFinite(duration) || duration <= 0
                    || !Double.isFinite(origin) || anchors == null) {
                throw new IllegalArgumentException("Invalid media clock source");
            }
            List<Anchor> ordered = new ArrayList<>(anchors);
            for (Anchor anchor : ordered) {
                if (anchor == null || !Double.isFinite(anchor.pts) || anchor.wallMillis <= 0) {
                    throw new IllegalArgumentException("Invalid media clock anchor");
                }
            }
            ordered.sort(Comparator.comparingDouble(Anchor::getPts));
            this.video = video;
            this.duration = duration;
            this.origin = origin;
            this.anchors = Collections.unmodifiableList(ordered);
        }

        /** 只在有实际断点的地方截断录像，正常 P 分片接续沿用整场时间。 */
        public List<Double> boundaries(double offset, Source previous) {
            List<Double> cuts = new ArrayList<>();
            if (previous != null && !anchors.isEmpty() && !previous.anchors.isEmpty()) {
                Anchor last = previous.anchors.get(previous.anchors.size() - 1);
                Anchor first = anchors.get(0);
                double elapsed = previous.duration - (last.pts - previous.origin) + first.pts - origin;
                if (Math.abs((first.wallMillis - last.wallMillis) / 1000.0 - elapsed) > MAX_CLOCK_DRIFT_SECONDS) {
                    cuts.add(offset);
                }
            } else if (previous != null && anchors.isEmpty() != previous.anchors.isEmpty()) {
                cuts.add(offset);
            }
            for (int i = 1; i < anchors.size(); i++) {
                Anchor left = anchors.get(i - 1), right = anchors.get(i);
                if (!continuous(left, right)) {
                    cuts.add(offset + Math.max(0, Math.min(duration, left.pts - origin)));
                    cuts.add(offset + Math.max(0, Math.min(duration, right.pts - origin)));
                }
            }
            return cuts;
        }

        /** 只在连续锚点对内插值；回拨形成多个对应位置时，拒绝猜测归属。 */
        public Double locate(long wallMillis) {
            Double located = null;
            for (int index = 1; index < anchors.size(); index++) {
                Anchor a = anchors.get(index - 1), b = anchors.get(index);
                if (!continuous(a, b)) {
                    continue;
                }
                long lower = a.wallMillis - (index == 1 ? EDGE_EXTRAPOLATION_SECONDS * 1000L : 0);
                long upper = b.wallMillis
                        + (index == anchors.size() - 1 ? EDGE_EXTRAPOLATION_SECONDS * 1000L : 0);
                if (wallMillis < lower || wallMillis > upper) {
                    continue;
                }
                double seek = ptsAt(a, b, wallMillis) - origin;
                if (seek < 0 || seek >= duration) {
                    continue;
                }
                if (located != null && Double.compare(located, seek) != 0) {
                    return null;
                }
                located = seek;
            }
            return located;
        }

        /** 局部连续性标准不随断流兼容而放宽。 */
        private static boolean continuous(Anchor a, Anchor b) {
            double wallDelta = (b.wallMillis - a.wallMillis) / 1000.0;
            double ptsDelta = b.pts - a.pts;
            return wallDelta > 0 && ptsDelta > 0
                    && Math.abs(wallDelta - ptsDelta) <= MAX_CLOCK_DRIFT_SECONDS;
        }

        /** 两端仅按原三秒范围外推；锚点端值精确返回，避免共享边界产生浮点歧义。 */
        private static double ptsAt(Anchor a, Anchor b, long wall) {
            if (wall < a.wallMillis) return a.pts + (wall - a.wallMillis) / 1000.0;
            if (wall >= b.wallMillis) return b.pts + (wall - b.wallMillis) / 1000.0;
            return a.pts + (wall - a.wallMillis) * (b.pts - a.pts) / (b.wallMillis - a.wallMillis);
        }

    }

    public List<Source> read(List<File> videos) {
        List<Source> result = new ArrayList<>();
        for (File video : videos) {
            result.add(read(video));
        }
        return result;
    }

    private Source read(File video) {
        try {
            JSONObject meta = JSON.parseObject(MediaCmd.command(
                    "ffprobe", "-v", "error", "-show_entries",
                    "format=duration,start_time:stream=codec_type,codec_name,nal_length_size", "-of", "json",
                    video.getAbsolutePath()));
            JSONObject format = meta.getJSONObject("format");
            double duration = format.getDoubleValue("duration");
            double origin = format.getDoubleValue("start_time");
            int lengthSize = 4;
            for (Object entry : meta.getJSONArray("streams")) {
                JSONObject stream = (JSONObject) entry;
                if (!"video".equals(stream.getString("codec_type"))) {
                    continue;
                }
                if (!"h264".equals(stream.getString("codec_name"))) {
                    return new Source(video, duration, origin, Collections.emptyList());
                }
                if (stream.containsKey("nal_length_size")) {
                    lengthSize = stream.getIntValue("nal_length_size");
                }
            }
            List<Anchor> anchors = readAnchors(video, lengthSize);
            anchors.sort(Comparator.comparingDouble(Anchor::getPts));
            log.info("SEI clock indexed: {}, anchors: {}", video.getName(), anchors.size());
            return new Source(video, duration, origin, anchors);
        } catch (IOException | InterruptedException error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new StreamerRecordException(ErrorEnum.HIGHLIGHT_ANALYSIS_ERROR,
                    "Cannot index media clock: " + video.getName(), error);
        }
    }

    /** 包索引读取与媒体文件资源在此统一关闭，主流程只聚合时钟。 */
    private List<Anchor> readAnchors(File video, int lengthSize) throws IOException, InterruptedException {
        List<Anchor> anchors = new ArrayList<>();
            String packetIndex = MediaCmd.command(
                    "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_packets", "-show_entries",
                    "packet=pts_time,pos,size,flags", "-of", "compact=p=0:nk=0", video.getAbsolutePath());
            try (BufferedReader reader = new BufferedReader(new StringReader(packetIndex));
                 RandomAccessFile media = new RandomAccessFile(video, "r")) {
                String line;
                while ((line = reader.readLine()) != null) {
                    Anchor anchor = packetAnchor(line, media, lengthSize);
                    if (anchor != null) { anchors.add(anchor); }
                }
            }
        return anchors;
    }

    /** 每行包索引只读取关键帧的 AVCC 数据，其他包不载入内存。 */
    private Anchor packetAnchor(String line, RandomAccessFile media, int lengthSize) throws IOException {
        Map<String, String> values = new HashMap<>();
        for (String field : line.split("\\|")) {
            String[] pair = field.split("=", 2);
            if (pair.length == 2) { values.put(pair[0], pair[1]); }
        }
        if (!values.getOrDefault("flags", "").contains("K")) { return null; }
        int size = Integer.parseInt(values.get("size"));
        if (size <= 0 || size > 16 * 1024 * 1024) { throw new IOException("Invalid video packet size"); }
        byte[] packet = new byte[size];
        media.seek(Long.parseLong(values.get("pos")));
        media.readFully(packet);
        Long wall = timestamp(packet, lengthSize);
        return wall == null ? null : new Anchor(Double.parseDouble(values.get("pts_time")), wall);
    }

    /** 从 AVCC 封装的 NAL 中读取平台 SEI 绝对时间；没有时间消息时返回 null。 */
    public static Long timestamp(byte[] packet, int lengthSize) throws IOException {
        int offset = 0;
        while (offset + lengthSize <= packet.length) {
            int size = 0;
            for (int i = 0; i < lengthSize; i++) {
                size = (size << 8) | (packet[offset++] & 255);
            }
            if (size <= 0 || size > packet.length - offset) {
                throw new IOException("Invalid AVCC NAL length");
            }
            Long wall = (packet[offset] & 31) == 6 ? seiTimestamp(packet, offset, size) : null;
            if (wall != null) {
                return wall;
            }
            offset += size;
        }
        return null;
    }

    /** 去掉 SEI NAL 的防竞争字节，再按负载协议读取时间消息。 */
    private static Long seiTimestamp(byte[] packet, int offset, int size) throws IOException {
        ByteArrayOutputStream rbsp = new ByteArrayOutputStream();
        int zeros = 0;
        for (int i = offset + 1; i < offset + size; i++) {
            int value = packet[i] & 255;
            if (zeros >= 2 && value == 3) {
                zeros = 0;
                continue;
            }
            rbsp.write(value);
            zeros = value == 0 ? zeros + 1 : 0;
        }
        return payloadTimestamp(rbsp.toByteArray());
    }

    /** 只接收平台约定的 type 100 JSON 时间消息，拒绝长度越界的负载。 */
    private static Long payloadTimestamp(byte[] data) throws IOException {
        int i = 0;
        while (i < data.length - 1) {
            int type = 0, count = 0;
            while (i < data.length && (data[i] & 255) == 255) { type += 255; i++; }
            if (i >= data.length) { break; }
            type += data[i++] & 255;
            while (i < data.length && (data[i] & 255) == 255) { count += 255; i++; }
            if (i >= data.length) { break; }
            count += data[i++] & 255;
            if (count > data.length - i) { throw new IOException("Invalid SEI payload length"); }
            if (type == 100 && count > 0 && data[i] == '{') {
                JSONObject json = JSON.parseObject(new String(data, i, count, StandardCharsets.UTF_8));
                long wall = json.getLongValue("ts");
                if (wall > 1500000000000L && wall < 2000000000000L) { return wall; }
            }
            i += count;
        }
        return null;
    }

}
