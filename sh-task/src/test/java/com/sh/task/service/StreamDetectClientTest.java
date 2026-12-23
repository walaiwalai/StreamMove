package com.sh.task.service;

import com.sh.common.delivery.HighlightGame;
import com.sh.task.model.GameFrameDetection;
import com.sh.task.model.GameFrameDetection.*;
import java.util.Collections;
import java.util.Arrays;

import com.sh.task.model.OcrTextDetection;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class StreamDetectClientTest {
    @Test
    public void lolSamplingRequiresExplicitUnitsAndDisablesHudAndKillFeed() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            StreamDetectClient service = new StreamDetectClient();
            set(service, "host", "127.0.0.1");
            set(service, "port", String.valueOf(server.getPort()));
            set(service, "token", "test-token");
            String prefix = "{'metadata':{'game':'LOL','width':1280,'height':720},'detectUnits':";
            byte[] image = {1, 2};
            for (String units : Arrays.asList("[]", "[{'label':'tower'},{'label':'object'}]")) {
                server.enqueue(new MockResponse().setBody(prefix + units + "}"));
                assertFalse(service.hasLolChampionOrMinion(image));
            }
            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertEquals("/game/lol/detect?detectHud=false&detectKillFeed=false&detectUnits=true", request.getPath());
            assertEquals("Bearer test-token", request.getHeader("Authorization"));
            for (String label : Arrays.asList("ally_champion", "enemy_minion", "player", "champion", "minion")) {
                server.enqueue(new MockResponse().setBody(prefix + "[{'label':'tower'},{'label':'" + label + "'}]}"));
                assertTrue(service.hasLolChampionOrMinion(image));
            }
            for (String body : Arrays.asList("{}", prefix + "null}", prefix + "[{}]}",
                    prefix + "[{'label':'unknown'}]}", prefix.replace("LOL", "DELTA") + "[]}")) {
                server.enqueue(new MockResponse().setBody(body));
                try {
                    service.hasLolChampionOrMinion(image);
                    fail("Invalid scene response treated as an observation");
                } catch (IllegalArgumentException expected) {
                    assertTrue(expected.getMessage().contains("LOL"));
                }
            }
        }
    }

    @Test
    public void malformedOcrIsNotAnEmptyObservation() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            StreamDetectClient service = new StreamDetectClient();
            set(service, "host", "127.0.0.1");
            set(service, "port", String.valueOf(server.getPort()));
            for (String response : Arrays.asList("null", "[{}]", "[{'score':0.8}]", "[{'text':'score missing'}]")) {
                server.enqueue(new MockResponse().setBody(response));
                try {
                    service.recognize(new byte[]{1}, "frame.jpg");
                    fail("Malformed OCR response accepted " + response);
                } catch (IllegalStateException expected) {
                    assertTrue(expected.getMessage().contains("OCR"));
                }
            }
            server.enqueue(new MockResponse().setBody("[]"));
            assertTrue(service.recognize(new byte[]{1}, "frame.jpg").isEmpty());
        }
    }

    @Test
    public void sharedOcrUsesExistingMultipartProtocolAndParsesBoxes() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            StreamDetectClient service = new StreamDetectClient();
            set(service, "host", "127.0.0.1"); set(service, "port", String.valueOf(server.getPort())); set(service, "token", "test-token");
            server.enqueue(new MockResponse().setBody("[{\"text\":\"100\",\"score\":0.9,\"boxes\":[1,2,3,4]}]"));
            List<OcrTextDetection> result = service.recognize(new byte[]{1,2,3}, "frame.jpg");
            assertEquals("100", result.get(0).getText()); assertEquals(4, result.get(0).getBoxes().size());
            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertEquals("/ocrDet", request.getPath()); assertEquals("Bearer test-token", request.getHeader("Authorization"));
            assertTrue(request.getBody().readUtf8().contains("name=\"image\"; filename=\"frame.jpg\""));
        }
    }

    @Test
    public void typedDetectionPostsOneImageToTheRequestedGameAndPreservesNullAndZero() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            StreamDetectClient service = new StreamDetectClient();
            set(service, "host", "127.0.0.1");
            set(service, "port", String.valueOf(server.getPort()));
            set(service, "token", "test-token");
            String common = "{'width':1920,'height':1080,'health':null,'spectating':null,";
            server.enqueue(new MockResponse().setBody(common + "'game':'LOL','kills':0,'deaths':0,'assists':0,'killFeed':[[4,5]]}"));
            server.enqueue(new MockResponse().setBody(common + "'game':'VALORANT','ourAlive':2,'enemyAlive':0,"
                    + "'killFeed':[{'killer':'我','victim':'幽影','rowHash':-513158702989378944,'confidence':0.98}]}"));
            server.enqueue(new MockResponse().setBody(common + "'game':'DELTA','events':[{'type':'knockdown',"
                    + "'target':'对手','text':'击倒对手','actor':null}]}"));
            List<byte[]> images = Collections.singletonList(new byte[]{1, 2, 3});
            LolFrameDetection lol = (LolFrameDetection) service.detectFrames(HighlightGame.LOL, images).get(0);
            assertNull(lol.getHealth());
            assertEquals(Integer.valueOf(0), lol.getKills());
            assertEquals(Arrays.asList(4, 5), lol.getKillFeed().get(0));
            ValorantFrameDetection val = (ValorantFrameDetection) service.detectFrames(HighlightGame.VALORANT, images).get(0);
            assertEquals(Integer.valueOf(0), val.getEnemyAlive());
            assertEquals(Long.valueOf(-513158702989378944L), val.getKillFeed().get(0).getRowHash());
            DeltaFrameDetection delta = (DeltaFrameDetection) service.detectFrames(HighlightGame.DELTA, images).get(0);
            assertNull(delta.getEvents().get(0).getActor());
            for (String game : Arrays.asList("lol", "valorant", "delta")) {
                RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
                String query = "lol".equals(game) ? "?detectHealthBars=true" : "";
                assertEquals("/game/" + game + "/detect" + query, request.getPath());
                assertEquals("Bearer test-token", request.getHeader("Authorization"));
                assertTrue(request.getBody().readUtf8().contains("name=\"image\"; filename=\"frame.jpg\""));
            }
            assertEquals(3, server.getRequestCount());
        }
    }

    @Test
    public void invalidAndMismatchedObservationsDoNotBecomeEmptyFrames() {
        String common = "{'width':1920,'height':1080,'health':null,'spectating':null,";
        for (String entry : Arrays.asList("'game':'DELTA','events':[]", "'game':'LOL','kills':1,'killFeed':[]",
                "'game':'LOL','killFeed':[]", "'game':'LOL','kills':1,'deaths':null,'assists':2,'killFeed':[]",
                "'game':'LOL','kills':0,'deaths':0,'assists':0,'killFeed':[[null]]")) {
            try {
                GameFrameDetection.parse(HighlightGame.LOL, common + entry + "}");
                fail("Invalid response accepted");
            } catch (IllegalArgumentException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }

    @Test
    public void failedSecondFrameDoesNotReturnPartialBatchOrHoldCapacity() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            StreamDetectClient service = new StreamDetectClient();
            set(service, "host", "127.0.0.1");
            set(service, "port", String.valueOf(server.getPort()));
            set(service, "token", "test-token");
            String empty = "{'game':'DELTA','width':1920,'height':1080,'events':[],'health':null,'spectating':null}";
            server.enqueue(new MockResponse().setBody(empty));
            server.enqueue(new MockResponse().setResponseCode(503).setBody("Model unavailable"));
            server.enqueue(new MockResponse().setBody(empty));
            try {
                service.detectFrames(HighlightGame.DELTA, Arrays.asList(new byte[]{1}, new byte[]{2}));
                fail("Partial batch returned");
            } catch (RuntimeException expected) {
                assertNotNull(expected.getMessage());
            }
            assertEquals(1, service.detectFrames(HighlightGame.DELTA, Collections.singletonList(new byte[]{2})).size());
            assertEquals(3, server.getRequestCount());
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void oversizedBatchFailsBeforeNetworkAccess() {
        new StreamDetectClient().detectFrames(HighlightGame.LOL, Collections.nCopies(9, new byte[]{1}));
    }

    private void set(Object bean, String name, Object value) throws Exception {
        Field field = bean.getClass().getDeclaredField(name); field.setAccessible(true); field.set(bean, value);
    }
}
