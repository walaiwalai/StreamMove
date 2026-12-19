package com.sh.engine.model.highlight.core;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.GameFrameDetection.LolFrameDetection;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.processor.plugin.highlight.lol.LolRemoteHighlightRules;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class LolFrameDetectionTest {
    private static final String META = "{'metadata':{'game':'LOL','width':1920,'height':1080},";
    private static final String HUD = "'detectHud':{'health':268,'maxHealth':3293,"
            + "'dead':true,'respawnSeconds':46,'kills':7,'deaths':1,'assists':2,'combo':3,'gameTime':1053},";

    @Test
    public void groupedFramePreservesRowsAndDeathEvidence() {
        LolFrameDetection frame = parse(META + HUD + "'detectKillFeed':[[{'label':'E-KILLED'},"
                + "{'label':'MYSELF_KILL','champion':{'name':'雷克顿','score':0.91}}],"
                + "[{'label':'E-KILL'},{'label':'MYSELF_KILLED'}]],'detectItems':[null,null]}");
        assertEquals(1920, frame.getWidth());
        assertEquals(Integer.valueOf(268), frame.getHealth());
        assertTrue(frame.getDead());
        assertEquals(Integer.valueOf(46), frame.getRespawnSeconds());
        assertEquals(Integer.valueOf(1053), frame.getGameTime());
        assertEquals(Arrays.asList(Arrays.asList(5, 4), Arrays.asList(1, 8)), frame.getKillFeed());
        LolFrameDetection off = parse(META + "'detectHud':null,'detectKillFeed':null}");
        assertNull(off.getKills());
        assertNull(off.getHealthBars());
        assertTrue(off.getKillFeed().isEmpty());
    }

    @Test
    public void repeatedRowsDoNotAddKillsAndLegacyFlagIsIgnored() {
        String feed = "'detectKillFeed':[[{'label':'MYSELF_KILL'}]]}";
        String kill = META + "'detectHud':{'health':null,'kills':7,'deaths':0,'assists':2}," + feed;
        String first = kill.replace("'kills':7", "'kills':6");
        String legacy = kill.replace("'health':null", "'health':null,'spectating':true");
        LolRemoteHighlightRules rules = new LolRemoteHighlightRules();
        Frame start = new Frame(0, "fixture", parse(first));
        Frame stable = new Frame(1, "fixture", parse(first));
        Frame confirmed = new Frame(3, "fixture", parse(kill));
        assertEquals(1, rules.observe(Arrays.asList(start, stable, new Frame(2, "fixture", parse(kill)),
                confirmed), false).getObservedSelfKills());
        assertEquals(1, rules.observe(Arrays.asList(start, stable, new Frame(2, "fixture", parse(legacy)),
                confirmed), false).getObservedSelfKills());
    }

    @Test
    public void cachedFramesOmitLegacyFlagAndStillParse() {
        String flat = "{'game':'LOL','width':1920,'height':1080,'health':null,'spectating':true,"
                + "'kills':0,'deaths':0,'assists':0,'killFeed':[]}";
        String saved = JSON.toJSONString(parse(flat), SerializerFeature.WriteMapNullValue);
        assertFalse(saved.contains("spectating"));
        assertEquals(Integer.valueOf(0), parse(saved).getKills());
    }

    @Test
    public void healthBarsKeepUnknownRatiosAndSurviveFrameCache() {
        String start = META + "'detectHud':null,'detectKillFeed':null,'detectHealthBars':";
        String bars = "{'self':{'x':999,'y':211,'healthRatio':1.0},"
                + "'allies':[{'x':2,'y':4,'healthRatio':null}],"
                + "'enemies':[{'x':1016,'y':213,'healthRatio':0.085}]}";
        LolFrameDetection frame = parse(start + bars + "}");
        LolFrameDetection cached = parse(JSON.toJSONString(frame, SerializerFeature.WriteMapNullValue));
        for (LolFrameDetection sample : Arrays.asList(frame, cached)) {
            assertNull(sample.getHealth());
            assertEquals(1.0, sample.getHealthBars().getSelf().getHealthRatio(), 0);
            assertNull(sample.getHealthBars().getAllies().get(0).getHealthRatio());
            GameFrameDetection.HealthBar enemy = sample.getHealthBars().getEnemies().get(0);
            assertEquals(Integer.valueOf(1016), enemy.getX());
            assertEquals(Integer.valueOf(213), enemy.getY());
            assertEquals(0.085, enemy.getHealthRatio(), 0);
        }
        assertNull(parse(start + "null}").getHealthBars());
        LolFrameDetection empty = parse(start + "{'self':null,'allies':[],'enemies':[]}}");
        assertNull(empty.getHealthBars().getSelf());
        assertTrue(empty.getHealthBars().getEnemies().isEmpty());
    }

    @Test
    public void extraFieldsCannotOverrideValidatedHealthBars() {
        String start = META + "'detectHud':null,'detectKillFeed':null,'detectHealthBars':";
        String bar = "{'x':1,'y':2,'healthRatio':null,'health_ratio':true,'x_':-9,'y_':-4}";
        String bars = "{'self':" + bar + ",'allies':[" + bar + "],'enemies':[],'enemies_':[" + bar + "]}";
        LolFrameDetection frame = parse(start + bars + "}");
        for (GameFrameDetection.HealthBar item : Arrays.asList(frame.getHealthBars().getSelf(),
                frame.getHealthBars().getAllies().get(0))) {
            assertNull(item.getHealthRatio());
            assertEquals(Integer.valueOf(1), item.getX());
            assertEquals(Integer.valueOf(2), item.getY());
        }
        assertTrue(frame.getHealthBars().getEnemies().isEmpty());
        String cache = JSON.toJSONString(frame, SerializerFeature.WriteMapNullValue);
        assertNull(parse(cache.replace("healthBars", "health_bars")).getHealthBars());
    }

    @Test
    public void malformedHealthBarsAreRejected() {
        String start = META + HUD + "'detectKillFeed':[],'detectHealthBars':";
        String bars = "{'self':null,'allies':[],'enemies':[{'x':1,'y':2,'healthRatio':0.5}]}";
        for (String value : Arrays.asList("[]", "{}", "{'allies':[null],'enemies':[]}",
                bars.replace("0.5", "-0.1"), bars.replace("0.5", "1.1"),
                bars.replace("0.5", "true"), bars.replace("'x':1", "'x':-0.5"),
                bars.replace("null", "{'x':1,'y':2,'healthRatio':''}"),
                bars.replace("'x':1", "'x':1920"), bars.replace("'y':2", "'y':-1"))) {
            try {
                parse(start + value + "}");
                fail("Malformed health bar accepted");
            } catch (IllegalArgumentException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }

    @Test
    public void otherGamesStillRequireSpectating() {
        for (HighlightGame game : Arrays.asList(HighlightGame.VALORANT, HighlightGame.DELTA)) {
            String frame = "{'game':'" + game + "','width':1920,'height':1080,'health':null,'killFeed':[],'events':[]";
            GameFrameDetection watched = GameFrameDetection.parse(game, frame + ",'spectating':true}");
            assertEquals(Boolean.TRUE, JSON.parseObject(JSON.toJSONString(watched)).getBoolean("spectating"));
            try {
                GameFrameDetection.parse(game, frame + "}");
                fail("Missing spectator flag accepted");
            } catch (IllegalArgumentException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }

    @Test
    public void missingOrMalformedSectionsAreRejected() {
        for (String body : Arrays.asList(META + "'detectKillFeed':[]}", META + "'detectHud':null}",
                META + HUD + "'detectKillFeed':[[4,5]]}", META + HUD + "'detectKillFeed':[[{'label':'bad'}]]}",
                META + HUD + "'detectKillFeed':[null]}", META + "'detectHud':{},'detectKillFeed':[]}")) {
            try {
                parse(body);
                fail("Malformed frame accepted");
            } catch (IllegalArgumentException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }

    private static LolFrameDetection parse(String body) {
        return (LolFrameDetection) GameFrameDetection.parse(HighlightGame.LOL, body);
    }
}
