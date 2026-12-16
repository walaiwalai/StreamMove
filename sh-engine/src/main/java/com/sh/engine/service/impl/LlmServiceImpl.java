package com.sh.engine.service.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.config.utils.EnvUtil;
import com.sh.engine.task.ComputeTasks;
import com.sh.engine.task.TaskType;
import javax.annotation.Resource;
import com.sh.engine.service.LlmService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

@Service
@Slf4j
public class LlmServiceImpl implements LlmService {
    private static final int CAPACITY_WAIT_SECONDS = 30;
    private final Semaphore localCapacity = new Semaphore(TaskType.LLM.getThreads());
    @Resource private ComputeTasks computeTasks;

    @Value("${langchain4j.open-ai.api-key:}")
    private String apiKey;

    @Value("${langchain4j.open-ai.base-url:}")
    private String baseUrl;

    @Value("${langchain4j.open-ai.model-name:}")
    private String modelName;

    private static final String MULTIMODAL_FORMAT = "json_object";
    private ChatLanguageModel chatModel;
    private ChatLanguageModel multimodalModel;
    private static final double MULTIMODAL_TEMPERATURE = 0.0;

    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(
            4, 8, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(128),
            new ThreadPoolExecutor.CallerRunsPolicy()
    );

    @PostConstruct
    public void init() {
        if (!EnvUtil.isTaskMode()) { return; }
        if (StringUtils.isAnyBlank(apiKey, baseUrl, modelName)) {
            log.info("LLM is not configured");
            return;
        }
        try {
            OpenAiChatModel.OpenAiChatModelBuilder builder = OpenAiChatModel.builder()
                    .apiKey(apiKey)
                    .baseUrl(baseUrl)
                    .modelName(modelName)
                    .timeout(Duration.ofMinutes(10)).maxRetries(0);
            this.chatModel = builder.build();
            this.multimodalModel = builder.responseFormat(MULTIMODAL_FORMAT)
                    .temperature(MULTIMODAL_TEMPERATURE).build();
            log.info("LlmService initialized, baseUrl: {}, model: {}", baseUrl, modelName);
        } catch (RuntimeException e) {
            log.warn("LLM client initialization failed, errorType: {}", e.getClass().getName());
        }
    }

    @Override
    public boolean isEnabled() { return !EnvUtil.isTaskMode() || multimodalModel != null; }

    @Override
    public <T> T chat(String prompt, Class<T> resultType) {
        if (!EnvUtil.isTaskMode()) {
            JSONObject result = computeTasks.chatText(prompt);
            return result == null ? null : result.toJavaObject(resultType);
        }
        if (chatModel == null) {
            throw new UnsupportedOperationException("LLM is not available: check langchain4j.open-ai configuration");
        }
        boolean acquired = false;
        try {
            acquired = localCapacity.tryAcquire(CAPACITY_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!acquired) { throw new IllegalStateException("Local model capacity reached"); }
            return parseResponse(chatModel.generate(prompt), resultType);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Local model admission interrupted", interrupted);
        } finally {
            if (acquired) { localCapacity.release(); }
        }
    }

    @Override
    public JSONObject chat(List<Content> content) throws IOException {
        if (!EnvUtil.isTaskMode()) {
            try { return computeTasks.chat(content); }
            catch (RuntimeException error) { throw new IOException("Remote model task failed", error); }
        }
        if (!isEnabled()) { throw new IOException("LLM is not available: check langchain4j.open-ai configuration"); }
        if (content == null || content.isEmpty()) { throw new IllegalArgumentException("Missing model input"); }
        long started = System.nanoTime();
        Response<AiMessage> response;
        boolean acquired = false;
        try {
            acquired = localCapacity.tryAcquire(CAPACITY_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!acquired) { throw new IOException("Local model capacity reached"); }
            response = multimodalModel.generate(Collections.singletonList(UserMessage.from(content)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Local model admission interrupted", interrupted);
        } catch (RuntimeException error) {
            throw new IOException("OpenAI-compatible model request failed", error);
        } finally {
            if (acquired) { localCapacity.release(); }
        }
        if (response == null || response.finishReason() != FinishReason.STOP || response.content() == null
                || response.content().hasToolExecutionRequests() || StringUtils.isBlank(response.content().text())) {
            throw new IOException("Model did not return a complete text reply");
        }
        JSONObject result = new JSONObject(true);
        result.put("transport", "openai-compatible-http");
        result.put("requestId", UUID.randomUUID().toString());
        // SDK 0.35 的 Response 不暴露服务端模型名，不能把配置值当作实际响应模型。
        result.put("requestedModel", modelName);
        result.put("responseFormat", MULTIMODAL_FORMAT);
        result.put("finishReason", response.finishReason().name());
        result.put("finalResponse", response.content().text());
        result.put("seconds", (System.nanoTime() - started) / 1_000_000_000.0);
        return result;
    }

    @Override
    public <T> CompletableFuture<T> chatAsync(String prompt, Class<T> resultType) {
        return CompletableFuture.supplyAsync(() -> chat(prompt, resultType), EXECUTOR);
    }

    private <T> T parseResponse(String response, Class<T> resultType) {
        String jsonStr = extractJson(response);
        return JSON.parseObject(jsonStr, resultType);
    }

    private String extractJson(String content) {
        if (content == null) {
            return "{}";
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return content.substring(start, end + 1);
        }
        return content;
    }
}
