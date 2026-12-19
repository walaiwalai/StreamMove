package com.sh.engine.service.impl;

import cn.hutool.extra.spring.SpringUtil;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.env.MapPropertySource;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class LlmServiceImplTest {
    private ApplicationContext previousContext;
    private StaticApplicationContext roleContext;
    @Before
    public void taskRole() {
        previousContext = SpringUtil.getApplicationContext();
        roleContext = new StaticApplicationContext();
        roleContext.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role",
                Collections.singletonMap("streammove.mode", "task")));
        new SpringUtil().setApplicationContext(roleContext);
        try { start(); } catch (Exception error) { throw new IllegalStateException(error); }
    }
    @After
    public void restoreRole() {
        new SpringUtil().setApplicationContext(previousContext);
        roleContext.close();
    }

    private MockWebServer server;
    private LlmServiceImpl service;

    private void start() throws Exception {
        server = new MockWebServer(); server.start();
        service = new LlmServiceImpl();
        set("apiKey", "test-model-key");
        set("baseUrl", server.url("/v1/").toString());
        set("modelName", "self-hosted-vision");
        service.init();
    }

    @After public void stop() throws Exception { server.shutdown(); }

    @Test public void oldOpenAiSettingsSendAllImagesWithoutHarnessOrConversationHistory() throws Exception {
        List<Content> content = new ArrayList<>();
        content.add(TextContent.from("original prompt and evidence"));
        for (int i = 0; i < 26; i++) {
            content.add(TextContent.from("frame " + i));
            content.add(ImageContent.from("image-data-" + i, "image/jpeg"));
        }
        server.enqueue(reply("stop", "{\"keep\":false,\"score\":3}"));
        server.enqueue(reply("stop", "{\"keep\":false,\"score\":3}"));
        JSONObject first = service.chat(content), second = service.chat(content);
        assertTrue(service.isEnabled());
        assertNotEquals(first.getString("requestId"), second.getString("requestId"));
        assertEquals("openai-compatible-http", first.getString("transport"));
        assertEquals("STOP", first.getString("finishReason"));
        assertEquals("self-hosted-vision", first.getString("requestedModel"));
        assertFalse(first.containsKey("responseModel"));
        assertFalse(first.containsKey("sessionId"));
        assertFalse(first.toJSONString().contains("test-model-key"));
        for (int call = 0; call < 2; call++) {
            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("/v1/chat/completions", request.getPath());
            assertEquals("Bearer test-model-key", request.getHeader("Authorization"));
            assertNull(request.getHeader("Cookie"));
            JSONObject body = JSON.parseObject(request.getBody().readUtf8());
            assertEquals("self-hosted-vision", body.getString("model"));
            assertTrue(body.containsKey("temperature"));
            assertEquals(0d, body.getDoubleValue("temperature"), 0d);
            assertEquals("json_object", body.getJSONObject("response_format").getString("type"));
            JSONArray messages = body.getJSONArray("messages");
            assertEquals(1, messages.size());
            assertEquals("user", messages.getJSONObject(0).getString("role"));
            JSONArray blocks = messages.getJSONObject(0).getJSONArray("content");
            assertEquals(53, blocks.size());
            assertEquals("original prompt and evidence", blocks.getJSONObject(0).getString("text"));
            for (int i = 0; i < 26; i++) {
                assertEquals("frame " + i, blocks.getJSONObject(1 + i * 2).getString("text"));
                assertEquals("data:image/jpeg;base64,image-data-" + i,
                        blocks.getJSONObject(2 + i * 2).getJSONObject("image_url").getString("url"));
            }
        }
    }

    @Test public void ordinaryTextCallsKeepTheirExistingParsingAndEndpoint() throws Exception {
        server.enqueue(reply("stop", "prefix {\"ok\":true} suffix"));
        assertTrue(service.chat("ordinary text request", JSONObject.class).getBooleanValue("ok"));
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertEquals("/v1/chat/completions", request.getPath());
        JSONObject body = JSON.parseObject(request.getBody().readUtf8());
        assertEquals("ordinary text request", body.getJSONArray("messages").getJSONObject(0).getString("content"));
    }

    @Test public void imageRequestsRequireJsonAndLeaveTextRequestsUnchanged() throws Exception {
        JSONObject answer = new JSONObject(); answer.put("reason", "Picture contains \"TEST\"");
        server.enqueue(reply("stop", answer.toJSONString()));
        List<Content> content = new ArrayList<>();
        content.add(TextContent.from("Return a JSON object")); content.add(ImageContent.from("data:image/png;base64,AQID"));
        JSONObject result = service.chat(content);
        assertEquals("json_object", result.getString("responseFormat"));
        assertEquals(answer, JSON.parseObject(result.getString("finalResponse")));
        JSONObject body = JSON.parseObject(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertEquals("json_object", body.getJSONObject("response_format").getString("type"));
        assertEquals("data:image/png;base64,AQID", body.getJSONArray("messages").getJSONObject(0)
                .getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url"));
        server.enqueue(reply("stop", "prefix {\"ok\":true} suffix"));
        assertTrue(service.chat("ordinary text request", JSONObject.class).getBooleanValue("ok"));
        body = JSON.parseObject(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertFalse(body.containsKey("response_format"));
        assertEquals(2, server.getRequestCount());
    }

    @Test public void unsupportedJsonModeFailsWithoutRemovingTheConstraintOrRetrying() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"message\":\"unsupported response_format\",\"type\":\"invalid_request_error\"}}"));
        expectMultimodalFailure();
        assertEquals(1, server.getRequestCount());
        JSONObject body = JSON.parseObject(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertEquals("json_object", body.getJSONObject("response_format").getString("type"));
    }

    @Test public void ossDataUrlIsForwardedAsAnImageWithoutDoubleEncoding() throws Exception {
        server.enqueue(reply("stop", "{\"ok\":true}"));
        String dataUrl = "data:image/png;base64,AQID";
        List<Content> content = new ArrayList<>();
        content.add(TextContent.from("review")); content.add(ImageContent.from(dataUrl));
        service.chat(content);
        JSONObject body = JSON.parseObject(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertEquals(dataUrl, body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                .getJSONObject(1).getJSONObject("image_url").getString("url"));
    }

    @Test public void truncatedFilteredAndToolRepliesAreNotCompletedReviews() throws Exception {
        for (String reason : new String[]{"length", "content_filter", "tool_calls"}) {
            server.enqueue(reply(reason, "{\"keep\":true}"));
            expectMultimodalFailure();
        }
        assertEquals(3, server.getRequestCount());
    }

    @Test public void ordinaryTextRejectsIncompleteRepliesEvenWithParseableJson() {
        for (String reason : new String[]{"length", "content_filter", "tool_calls", "stop"}) {
            server.enqueue(reply(reason, "stop".equals(reason) ? " " : "{\"ok\":true}"));
            try {
                service.chat("ordinary text request", JSONObject.class);
                fail("Incomplete ordinary reply accepted " + reason);
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("complete text reply"));
            }
        }
        assertEquals(4, server.getRequestCount());
    }

    @Test public void emptyReplyIsNotACompletedReview() throws Exception {
        server.enqueue(reply("stop", " "));
        expectMultimodalFailure();
    }

    @Test public void authenticationFailureDoesNotRetryOrFallBack() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"message\":\"unauthorized\",\"type\":\"authentication_error\"}}"));
        expectMultimodalFailure();
        assertEquals(1, server.getRequestCount());
    }

    @Test public void missingOldSettingsRemainOptionalUntilInvoked() throws Exception {
        service = new LlmServiceImpl(); service.init();
        assertFalse(service.isEnabled());
        expectMultimodalFailure();
        assertEquals(0, server.getRequestCount());
    }

    @Test public void directFineReviewAndTextWorkerShareCapacityAndRestoreInterruptedWaiter() throws Exception {
        ChatLanguageModel vision = Mockito.mock(ChatLanguageModel.class);
        ChatLanguageModel text = Mockito.mock(ChatLanguageModel.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.when(vision.generate(ArgumentMatchers.anyList())).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) { throw new AssertionError("Model gate timed out"); }
            return Response.from(AiMessage.from("{\"ok\":true}"),
                    null, FinishReason.STOP);
        });
        Mockito.when(text.generate(ArgumentMatchers.anyList())).thenReturn(
                Response.from(AiMessage.from("{\"ok\":true}"), null, FinishReason.STOP));
        Field model = LlmServiceImpl.class.getDeclaredField("multimodalModel");
        model.setAccessible(true); model.set(service, vision);
        model = LlmServiceImpl.class.getDeclaredField("chatModel"); model.setAccessible(true); model.set(service, text);
        Field capacity = LlmServiceImpl.class.getDeclaredField("localCapacity"); capacity.setAccessible(true);
        Semaphore permit = (Semaphore) capacity.get(service);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicReference<Thread> waiter = new AtomicReference<>();
        try {
            Future<JSONObject> fine = pool.submit(() -> service.chat(Collections.singletonList(TextContent.from("fine"))));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            Future<Boolean> worker = pool.submit(() -> {
                waiter.set(Thread.currentThread());
                try { service.chat("worker", JSONObject.class); return false; }
                catch (IllegalStateException interrupted) {
                    return interrupted.getCause() instanceof InterruptedException && Thread.currentThread().isInterrupted();
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!permit.hasQueuedThreads() && System.nanoTime() < deadline) { Thread.yield(); }
            assertTrue("Text call bypassed shared capacity", permit.hasQueuedThreads());
            waiter.get().interrupt();
            assertTrue(worker.get(3, TimeUnit.SECONDS));
            Mockito.verifyZeroInteractions(text);
            release.countDown();
            assertEquals("STOP", fine.get(3, TimeUnit.SECONDS).getString("finishReason"));
            assertTrue(service.chat("retry", JSONObject.class).getBooleanValue("ok"));
            assertEquals(1, permit.availablePermits());
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    private void expectMultimodalFailure() throws Exception {
        try { service.chat(Collections.singletonList(TextContent.from("review"))); fail("incomplete reply accepted"); }
        catch (IOException expected) { assertFalse(expected.toString().contains("test-model-key")); }
    }

    private MockResponse reply(String reason, String text) {
        JSONObject message = new JSONObject(); message.put("role", "assistant"); message.put("content", text);
        JSONObject choice = new JSONObject(); choice.put("index", 0); choice.put("message", message); choice.put("finish_reason", reason);
        JSONObject body = new JSONObject(); body.put("id", "server-response-id"); body.put("model", "server-model-name");
        body.put("object", "chat.completion"); body.put("choices", Collections.singletonList(choice));
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body.toJSONString());
    }

    private void set(String name, Object value) throws Exception {
        Field field = LlmServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true); field.set(service, value);
    }
}
