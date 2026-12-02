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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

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
 *
 * <p><b>流式（M3 任务 3.10.4）</b>：{@link #chatStream} 以 {@code stream=true} 请求
 * SSE 增量（每行 {@code data: {...}}，终结符 {@code data: [DONE]}），逐段回调后返回聚合全文。
 * 流式请求关闭 {@code response_format}（JSON 约束与逐段消费互斥）；流式重试只在
 * <b>尚未向调用方推送任何增量</b>时发生——已推出去的 token 无法撤回重放，
 * 此时直接抛出（由上层决定是否整段重生成）。</p>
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

    /**
     * 流式对话补全：SSE 增量逐段回调，返回聚合全文。
     *
     * <p>重试口径见类注释：仅当本轮尚未推送任何增量时才允许重试，
     * 否则立即抛出（不可撤回已推送内容）。</p>
     */
    @Override
    public ChatResponse chatStream(ChatContext context, Consumer<String> onToken) {
        if (context == null || context.isEmpty()) {
            throw new IllegalArgumentException("对话上下文不能为空");
        }
        if (onToken == null) {
            throw new IllegalArgumentException("增量回调不能为空");
        }
        String body = buildRequestBody(context, true);
        int maxAttempts = config.getMaxRetries() + 1;
        for (int attempt = 1; ; attempt++) {
            HttpRequest request = buildRequest(body, true);
            StringBuilder collected = new StringBuilder();
            AtomicInteger emitted = new AtomicInteger();
            long startNanos = System.nanoTime();
            try {
                HttpResponse<Stream<String>> response = httpClient.send(request, HttpResponse.BodyHandlers.ofLines());
                int status = response.statusCode();
                if (status < 200 || status >= 300) {
                    String errorSnippet = drainSnippet(response.body());
                    if (isRetryableHttpStatus(status) && attempt < maxAttempts) {
                        log.warn("LLM 供应商 {} 流式请求返回可重试状态 {}，第 {}/{} 次重试",
                                config.getSupplier(), status, attempt, maxAttempts);
                        backoff(attempt);
                        continue;
                    }
                    if (isRetryableHttpStatus(status)) {
                        throw new ExternalApiException(ResultCode.EXTERNAL_LLM, config.getSupplier(), true);
                    }
                    log.error("LLM 供应商 {} 流式请求失败({}): {}", config.getSupplier(), status, errorSnippet);
                    throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                            config.getSupplier() + " LLM 流式调用失败(" + status + ")", config.getSupplier(), false);
                }
                try (Stream<String> lines = response.body()) {
                    lines.forEach(line -> consumeSseLine(line, collected, onToken, emitted));
                }
                String content = collected.toString();
                if (content.isBlank()) {
                    log.error("LLM 供应商 {} 流式响应未产生任何增量内容", config.getSupplier());
                    throw new ExternalApiException(ResultCode.EXTERNAL_LLM, config.getSupplier(), false);
                }
                long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                log.info("LLM 流式调用完成 supplier={} model={} 耗时={}ms 增量段数={} 输出={}字符",
                        config.getSupplier(), config.getModel(), elapsedMs, emitted.get(), content.length());
                return new ChatResponse(content, config.getSupplier(), config.getModel());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                        config.getSupplier() + " LLM 流式调用被中断", config.getSupplier(), false);
            } catch (IOException e) {
                // 超时/连接/IO：仅在本轮未推送任何增量时可重试
                if (emitted.get() == 0 && attempt < maxAttempts) {
                    log.warn("LLM 供应商 {} 流式请求网络异常（第 {}/{} 次），准备重试: {}",
                            config.getSupplier(), attempt, maxAttempts, e.getMessage());
                    backoff(attempt);
                    continue;
                }
                if (emitted.get() > 0) {
                    log.warn("LLM 供应商 {} 流式中断，已推送 {} 段，无法重试重放",
                            config.getSupplier(), emitted.get());
                }
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM, config.getSupplier(), true);
            }
        }
    }

    /**
     * 消费一行 SSE：只取 {@code data:} 负载中的 choices[0].delta.content；
     * {@code [DONE]}、事件元信息（event:/id:/空行）与非增量块（仅 role/finish_reason）忽略。
     */
    private void consumeSseLine(String line, StringBuilder collected,
                               Consumer<String> onToken, AtomicInteger emitted) {
        if (line == null || line.isEmpty() || !line.startsWith("data:")) {
            return;
        }
        String payload = line.substring("data:".length()).trim();
        if (payload.isEmpty() || "[DONE]".equals(payload)) {
            return;
        }
        final JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (IOException e) {
            log.warn("LLM 供应商 {} 流式块解析失败，已跳过: {}", config.getSupplier(), abbreviate(payload));
            return;
        }
        JsonNode delta = root.path("choices").path(0).path("delta").path("content");
        if (delta.isMissingNode() || delta.isNull()) {
            return;
        }
        String piece = delta.asText();
        if (piece.isEmpty()) {
            return;
        }
        collected.append(piece);
        emitted.incrementAndGet();
        onToken.accept(piece);
    }

    /** 错误响应体摘要（流式错误路径无正文解析需求，取前几行用于日志） */
    private static String drainSnippet(Stream<String> lines) {
        try (Stream<String> body = lines) {
            return body.limit(5).map(String::trim).filter(s -> !s.isEmpty())
                    .reduce((a, b) -> a + " " + b).map(s -> abbreviate(s))
                    .orElse("(空响应体)");
        }
    }

    private static String abbreviate(String s) {
        return s.length() <= 200 ? s : s.substring(0, 199) + "…";
    }

    private String buildRequestBody(ChatContext context) {
        return buildRequestBody(context, false);
    }

    /**
     * 请求体组装。
     *
     * @param stream true = 流式（{@code stream=true}，且不注入 {@code response_format}：
     *               JSON 强约束与逐段消费互斥）
     */
    private String buildRequestBody(ChatContext context, boolean stream) {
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
        if (stream) {
            root.put("stream", true);
        } else if (config.isJsonMode()) {
            root.set("response_format", objectMapper.createObjectNode().put("type", "json_object"));
        }
        return root.toString();
    }

    private HttpRequest buildRequest(String body) {
        return buildRequest(body, false);
    }

    private HttpRequest buildRequest(String body, boolean stream) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(config.getBaseUrl() + CHAT_PATH))
                .timeout(Duration.ofMillis(config.getReadTimeoutMs()))
                .header("Authorization", "Bearer " + config.getApiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (stream) {
            builder.header("Accept", "text/event-stream");
        }
        return builder.build();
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
