package com.tripmap.common.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.result.ResultCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * OpenAI 兼容协议对话补全传输客户端（零 Spring，JDK HttpClient）。
 *
 * <p>{@code POST {baseUrl}/chat/completions}，Bearer 鉴权；可选强制
 * {@code response_format={"type":"json_object"}} 约束 JSON 输出。DeepSeek 与硅基流动
 * 均兼容该协议，换供应商只换 {@link LlmSupplierConfig}，传输逻辑复用。</p>
 *
 * <p><b>重试</b>：仅 408/429/5xx 与网络异常（超时/IO）指数退避重试，其余 4xx 不重试；
 * 重试耗尽抛 {@code ExternalApiException(retryable=true)}。响应结构非法（无 choices/
 * 无 content）属协议级不可重试失败，立即抛出 {@code retryable=false}。</p>
 */
public class OpenAiCompatibleChatClient implements ChatClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleChatClient.class);

    private static final String CHAT_PATH = "/chat/completions";

    private final LlmSupplierConfig config;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;

    public OpenAiCompatibleChatClient(LlmSupplierConfig config) {
        this.config = config;
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new IllegalStateException(
                    config.getSupplier() + " API Key 未配置：请设置对应环境变量（禁止硬编码/入库，AGENTS.md 第 5 节）");
        }
        if (config.getBaseUrl() == null || config.getBaseUrl().isBlank()) {
            throw new IllegalStateException(config.getSupplier() + " baseUrl 未配置");
        }
        if (config.getModel() == null || config.getModel().isBlank()) {
            throw new IllegalStateException(config.getSupplier() + " 模型名未配置");
        }
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(config.getConnectTimeoutMs()))
                .build();
    }

    @Override
    public ChatResponse chat(ChatContext context) {
        if (context == null || context.isEmpty()) {
            throw new IllegalArgumentException("对话上下文不能为空");
        }
        String body = buildRequestBody(context);
        int maxAttempts = config.getMaxRetries() + 1;
        for (int attempt = 1; ; attempt++) {
            HttpRequest request = buildRequest(body);
            long startNanos = System.nanoTime();
            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    String content = extractContent(response.body());
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                    log.info("LLM 调用完成 supplier={} model={} 耗时={}ms 轮次={} 输出={}字符",
                            config.getSupplier(), config.getModel(), elapsedMs, context.size(), content.length());
                    return new ChatResponse(content, config.getSupplier(), config.getModel());
                }
                if (isRetryableHttpStatus(status)) {
                    if (attempt < maxAttempts) {
                        log.warn("LLM 供应商 {} 返回可重试状态 {}，第 {}/{} 次重试",
                                config.getSupplier(), status, attempt, maxAttempts);
                        backoff(attempt);
                        continue;
                    }
                    throw new ExternalApiException(ResultCode.EXTERNAL_LLM, config.getSupplier(), true);
                }
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                        config.getSupplier() + " LLM 调用失败(" + status + ")", config.getSupplier(), false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                        config.getSupplier() + " LLM 调用被中断", config.getSupplier(), false);
            } catch (IOException e) {
                // 超时（HttpTimeoutException）与连接/IO 异常：可重试
                if (attempt < maxAttempts) {
                    log.warn("LLM 供应商 {} 网络异常（第 {}/{} 次），准备重试: {}",
                            config.getSupplier(), attempt, maxAttempts, e.getMessage());
                    backoff(attempt);
                    continue;
                }
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM, config.getSupplier(), true);
            }
        }
    }

    @Override
    public String supplier() {
        return config.getSupplier();
    }

    @Override
    public String model() {
        return config.getModel();
    }

    private String buildRequestBody(ChatContext context) {
        ArrayNode messageNodes = objectMapper.createArrayNode();
        for (ChatMessage message : context.messages()) {
            messageNodes.add(objectMapper.createObjectNode()
                    .put("role", message.role().wireValue())
                    .put("content", message.content()));
        }
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", config.getModel());
        root.set("messages", messageNodes);
        root.put("temperature", config.getTemperature());
        if (config.isJsonMode()) {
            root.set("response_format", objectMapper.createObjectNode().put("type", "json_object"));
        }
        return root.toString();
    }

    private HttpRequest buildRequest(String body) {
        return HttpRequest.newBuilder()
                .uri(URI.create(config.getBaseUrl() + CHAT_PATH))
                .timeout(Duration.ofMillis(config.getReadTimeoutMs()))
                .header("Authorization", "Bearer " + config.getApiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    /** 提取 choices[0].message.content；结构非法（无 choices/无 content）视为不可重试失败 */
    private String extractContent(String responseBody) {
        final JsonNode root;
        try {
            root = objectMapper.readTree(responseBody);
        } catch (IOException e) {
            log.error("LLM 供应商 {} 响应解析失败: {}", config.getSupplier(), responseBody, e);
            throw new ExternalApiException(ResultCode.EXTERNAL_LLM, config.getSupplier(), false);
        }
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isMissingNode() || content.isNull() || content.asText().isBlank()) {
            log.error("LLM 供应商 {} 响应缺少 message.content: {}", config.getSupplier(), responseBody);
            throw new ExternalApiException(ResultCode.EXTERNAL_LLM, config.getSupplier(), false);
        }
        return content.asText();
    }

    private boolean isRetryableHttpStatus(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    /** 指数退避：base * 2^(attempt-1) + [0, base) 抖动 */
    private void backoff(int attempt) {
        long base = config.getRetryBaseDelayMs();
        long delay = base * (1L << (attempt - 1))
                + ThreadLocalRandom.current().nextLong(Math.max(1, base));
        sleepNanos(delay * 1_000_000L);
    }

    private static void sleepNanos(long nanos) {
        long deadline = System.nanoTime() + nanos;
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0) {
            java.util.concurrent.locks.LockSupport.parkNanos(remaining);
        }
    }
}
