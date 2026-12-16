package com.sh.engine.processor.plugin.highlight.analysis;

import org.junit.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import static org.junit.Assert.*;

public class SeiMediaClockTest {
    private static final long WALL = 1796010000000L;

    @Test
    public void forwardGapKeepsBothReliableSidesButCannotBeInterpolatedOrCrossed() {
        SeiMediaClock.Source clock = new SeiMediaClock.Source(new File("source.mp4"), 400, 0,
                Arrays.asList(new SeiMediaClock.Anchor(0, WALL), new SeiMediaClock.Anchor(120, WALL + 120000),
                        new SeiMediaClock.Anchor(240, WALL + 300000), new SeiMediaClock.Anchor(360, WALL + 420000)));
        assertEquals(60, clock.locate(WALL + 60000), 0);
        assertEquals(300, clock.locate(WALL + 360000), 0);
        assertNull(clock.locate(WALL + 200000));
    }

    @Test
    public void invalidEdgesCannotExtrapolateIntoUnreliableIntervals() {
        SeiMediaClock.Source clock = new SeiMediaClock.Source(new File("source.mp4"), 244, 0,
                Arrays.asList(new SeiMediaClock.Anchor(0, WALL), new SeiMediaClock.Anchor(120, WALL + 180000),
                        new SeiMediaClock.Anchor(240, WALL + 300000), new SeiMediaClock.Anchor(242, WALL + 310000)));
        assertNull(clock.locate(WALL + 179000));
        assertNull(clock.locate(WALL + 301000));
        SeiMediaClock.Source invalid = new SeiMediaClock.Source(new File("source.mp4"), 120, 0,
                Arrays.asList(new SeiMediaClock.Anchor(0, WALL), new SeiMediaClock.Anchor(120, WALL + 180000)));
        assertNull(invalid.locate(WALL + 60000));
    }

    @Test
    public void backwardsClockRejectsAmbiguousPositionsOnly() {
        SeiMediaClock.Source clock = new SeiMediaClock.Source(new File("source.mp4"), 480, 0,
                Arrays.asList(new SeiMediaClock.Anchor(0, WALL), new SeiMediaClock.Anchor(120, WALL + 120000),
                        new SeiMediaClock.Anchor(240, WALL + 60000), new SeiMediaClock.Anchor(360, WALL + 180000),
                        new SeiMediaClock.Anchor(480, WALL + 300000)));
        assertNull(clock.locate(WALL + 90000));
        assertEquals(30, clock.locate(WALL + 30000), 0);
        assertEquals(330, clock.locate(WALL + 150000), 0);
    }

    @Test
    public void sharedAnchorsRemainUniqueAndInputsCannotMutateClock() {
        List<SeiMediaClock.Anchor> anchors = new ArrayList<>(Arrays.asList(
                new SeiMediaClock.Anchor(.033, WALL), new SeiMediaClock.Anchor(2.033, WALL + 2000),
                new SeiMediaClock.Anchor(4.033, WALL + 4000)));
        SeiMediaClock.Source clock = new SeiMediaClock.Source(new File("source.mp4"), 6, .022, anchors);
        anchors.clear();
        assertEquals(2.011, clock.locate(WALL + 2000), .000000001);
        try {
            clock.getAnchors().clear();
            fail("Clock anchors are mutable");
        } catch (UnsupportedOperationException expected) {
            assertEquals(3, clock.getAnchors().size());
        }
    }

    @Test
    public void realForwardAndTrailingJumpsDoNotInvalidateEarlierFootage() throws Exception {
        JSONArray cases;
        try (InputStream input = getClass().getResourceAsStream("/highlight/clock-jumps.json")) {
            cases = JSON.parseArray(new String(readBytes(input), StandardCharsets.UTF_8));
        }
        for (Object item : cases) {
            JSONObject fixture = (JSONObject) item;
            List<SeiMediaClock.Anchor> anchors = new ArrayList<>();
            for (Object value : fixture.getJSONArray("anchors")) {
                JSONObject a = (JSONObject) value;
                anchors.add(new SeiMediaClock.Anchor(a.getDoubleValue("pts"), a.getLongValue("wallMillis")));
            }
            SeiMediaClock.Source clock = new SeiMediaClock.Source(new File("source.mp4"),
                    fixture.getDoubleValue("duration"), 0, anchors);
            assertEquals(60, clock.locate(anchors.get(0).getWallMillis() + 60000), .02);
            SeiMediaClock.Anchor a = anchors.get(anchors.size() - 2), b = anchors.get(anchors.size() - 1);
            assertNull(clock.locate(a.getWallMillis() + (b.getWallMillis() - a.getWallMillis()) / 2));
        }
    }

    private byte[] readBytes(InputStream input) throws IOException {
        assertNotNull(input);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] bytes = new byte[4096];
        int count;
        while ((count = input.read(bytes)) >= 0) output.write(bytes, 0, count);
        return output.toByteArray();
    }
    @Test public void pairsAbsoluteClockWithPtsAndRejectsDiscontinuities() {
        SeiMediaClock.Source source = new SeiMediaClock.Source(new File("P01.mp4"), 20, .022,
                Arrays.asList(new SeiMediaClock.Anchor(.033, 1794031298940L),
                        new SeiMediaClock.Anchor(2.033, 1794031300940L)));
        assertEquals(1.011, source.locate(1794031299940L), .00001);
        assertNull(source.locate(1794031306000L));
        SeiMediaClock.Source discontinuity = new SeiMediaClock.Source(new File("P01.mp4"), 50, 0,
                Arrays.asList(new SeiMediaClock.Anchor(1, 1794031299000L), new SeiMediaClock.Anchor(2, 1794031330000L)));
        assertNull(discontinuity.locate(1794031300000L));
    }

    @Test public void readsSeiJsonFromAvccInsteadOfGuessingFromFilename() throws Exception {
        byte[] json = "{\"ts\":1794031298940}".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream nal = new ByteArrayOutputStream();
        nal.write(6); nal.write(100); nal.write(json.length); nal.write(json); nal.write(128);
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(packet);
        output.writeInt(nal.size()); output.write(nal.toByteArray());
        assertEquals(Long.valueOf(1794031298940L), SeiMediaClock.timestamp(packet.toByteArray(), 4));
        try { SeiMediaClock.timestamp(new byte[]{0, 0, 1, 0, 6}, 4); fail("malformed NAL accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("NAL")); }
    }

    @Test
    public void rejectsAnSeiPayloadThatExceedsItsNal() throws Exception {
        byte[] packet = {0, 0, 0, 5, 6, 100, 20, '{', (byte) 128};
        try {
            SeiMediaClock.timestamp(packet, 4);
            fail("Truncated SEI accepted");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("SEI payload"));
        }
    }

}
