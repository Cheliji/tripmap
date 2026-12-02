package com.tripmap.common.llm;

import com.tripmap.common.exception.ExternalApiException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAI 兼容协议传输客户端单测（M3 任务 3.1.3）。
 *
 * <p>MockWebServer 打桩，验证：请求体口径（model/messages/temperature/response_format）、
 * choices[0].message.content 提取、重试口径（429/5xx 退避，其余 4xx 不重试）、
 * 多角色序列化（system/user/assistant/tool）与密钥缺失 fail-fast。</p>
 */
class OpenAiCompatibleChatClientTest {

    private MockWebServer server;
    private LlmSupplierConfig.LlmSupplierConfigBuilder configBuilder;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        configBuilder = LlmSupplierConfig.builder()
                .supplier("DeepSeek")
                .apiKey("test-key-123")
                .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                .model("deepseek-chat")
                .connectTimeoutMs(1000)
                .readTimeoutMs(1000)
                .maxRetries(2)
                .retryBaseDelayMs(1);
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    private OpenAiCompatibleChatClient newClient() {
        return new OpenAiCompatibleChatClient(configBuilder.build());
    }

    @Test
    void 密钥缺失启动即失败() {
        assertThrows(IllegalStateException.class,
                () -> new OpenAiCompatibleChatClient(configBuilder.apiKey(" ").build()));
    }

    @Test
    void 成功请求与响应提取() throws Exception {
        System.out.println("===== 场景：成功请求与响应提取 =====");
        server.enqueue(new MockResponse().setResponseCode(200).setBody("""
                {"choices": [{"message": {"role": "assistant", "content": "{\\"summary\\": \\"ok\\"}"}}]}"""));

        ChatResponse response = newClient().chat(ChatContext.of("系统提示", "用户消息"));

        System.out.println("返回内容: " + response.content() + " supplier=" + response.supplier() + " model=" + response.model());
        assertEquals("{\"summary\": \"ok\"}", response.content());
        assertEquals("DeepSeek", response.supplier());
        assertEquals("deepseek-chat", response.model());

        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertEquals("/chat/completions", request.getPath());
        assertEquals("Bearer test-key-123", request.getHeader("Authorization"));
        String body = request.getBody().readUtf8();
        System.out.println("请求体: " + body);
        assertTrue(body.contains("\"model\":\"deepseek-chat\""), "应带模型: " + body);
        assertTrue(body.contains("\"role\":\"system\"") && body.contains("系统提示"), "应含 system 消息: " + body);
        assertTrue(body.contains("\"role\":\"user\"") && body.contains("用户消息"), "应含 user 消息: " + body);
        assertTrue(body.contains("\"response_format\":{\"type\":\"json_object\"}"), "应强制 JSON 输出: " + body);
        assertTrue(body.contains("\"temperature\":0.2"), "应带温度参数: " + body);
        System.out.println("断言通过: 路径/鉴权/模型/角色/JSON 约束/温度均正确");
    }

    @Test
    void 限流429触发重试后成功() {
        System.out.println("===== 场景：429 限流 → 重试后成功 =====");
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"choices\": [{\"message\": {\"content\": \"{}\"}}]}"));
        assertEquals("{}", newClient().chatText(ChatContext.of("s", "u")));
        assertEquals(2, server.getRequestCount());
        System.out.println("断言通过: 首次 429，重试 1 次后成功（共 2 次请求）");
    }

    @Test
    void 服务端5xx重试耗尽抛可重试异常() {
        System.out.println("===== 场景：连续 5xx 重试耗尽，抛可重试异常 =====");
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));
        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> newClient().chatText(ChatContext.of("s", "u")));
        assertTrue(e.isRetryable());
        assertEquals(3, server.getRequestCount());
        System.out.println("断言通过: 首次 + 2 次重试 = 3 次请求后耗尽，retryable=true");
    }

    @Test
    void 密钥401不重试直接失败() {
        System.out.println("===== 场景：401 鉴权失败，不重试直接失败 =====");
        server.enqueue(new MockResponse().setResponseCode(401));
        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> newClient().chatText(ChatContext.of("s", "u")));
        assertFalse(e.isRetryable());
        assertEquals(1, server.getRequestCount());
        System.out.println("断言通过: 401 不重试，retryable=false");
    }

    @Test
    void 响应缺choices视为失败且不重试() {
        System.out.println("===== 场景：响应缺 choices，协议级失败不重试 =====");
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"error\": \"x\"}"));
        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> newClient().chatText(ChatContext.of("s", "u")));
        assertFalse(e.isRetryable());
        assertEquals(1, server.getRequestCount());
        System.out.println("断言通过: 响应结构非法不重试");
    }

    @Test
    void 多角色消息按顺序序列化() throws Exception {
        System.out.println("===== 场景：system/user/assistant/tool 多角色按顺序序列化 =====");
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"choices\": [{\"message\": {\"content\": \"{}\"}}]}"));

        ChatContext context = ChatContext.create()
                .system("系统-1")
                .user("用户-1")
                .assistant("助手-1")
                .tool("工具-1")
                .append("追加的进度描述")
                .append(ChatMessage.Role.TOOL, "追加的工具结果");
        newClient().chat(context);

        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        String body = request.getBody().readUtf8();
        System.out.println("请求体 messages: " + body);
        assertTrue(body.contains("{\"role\":\"system\",\"content\":\"系统-1\"}"), "system 轮: " + body);
        assertTrue(body.contains("{\"role\":\"assistant\",\"content\":\"助手-1\"}"), "assistant 历史轮: " + body);
        assertTrue(body.contains("{\"role\":\"tool\",\"content\":\"工具-1\"}"), "tool 轮: " + body);
        assertTrue(body.contains("追加的进度描述") && body.contains("追加的工具结果"), "追加内容应进入上下文: " + body);
        int idxSys = body.indexOf("系统-1");
        int idxU = body.indexOf("用户-1");
        int idxA = body.indexOf("助手-1");
        int idxT = body.indexOf("工具-1");
        int idxAppend = body.indexOf("追加的进度描述");
        assertTrue(idxSys > 0 && idxSys < idxU && idxU < idxA && idxA < idxT && idxT < idxAppend,
                "消息顺序应为 system→user→assistant→tool→追加内容: " + body);
        System.out.println("断言通过: 多角色小写序列化、顺序保持、追加内容置于上下文末尾");

        assertThrows(IllegalArgumentException.class, () -> newClient().chat(ChatContext.create()));
        System.out.println("空上下文快速失败");
    }

    @Test
    void 流式增量逐段回调并聚合全文() throws Exception {
        System.out.println("===== 场景：流式（SSE）增量逐段回调 + 聚合全文（3.10.4） =====");
        String sse = """
                data: {"choices":[{"delta":{"role":"assistant","content":""}}]}

                data: {"choices":[{"delta":{"content":"灵隐寺"}}]}

                : keep-alive
                data: {"choices":[{"delta":{"content":"依山而建。"}}]}

                data: {"choices":[{"delta":{"content":"[1]"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                data: [DONE]

                """;
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse));

        java.util.List<String> tokens = new java.util.ArrayList<>();
        ChatResponse response = newClient().chatStream(ChatContext.of("s", "u"), tokens::add);

        System.out.println("增量段=" + tokens + "，聚合=" + response.content());
        assertEquals(java.util.List.of("灵隐寺", "依山而建。", "[1]"), tokens);
        assertEquals("灵隐寺依山而建。[1]", response.content());
        assertEquals("DeepSeek", response.supplier());

        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        String body = request.getBody().readUtf8();
        System.out.println("请求体: " + body);
        assertTrue(body.contains("\"stream\":true"), "流式请求应带 stream=true: " + body);
        assertFalse(body.contains("response_format"), "流式请求不注入 JSON 约束: " + body);
        assertEquals("text/event-stream", request.getHeader("Accept"));
        System.out.println("断言通过: 只取 delta.content，忽略 role/心跳/finish_reason，聚合结果与请求体口径均正确");
    }

    @Test
    void 流式请求限流429重试后成功() {
        System.out.println("===== 场景：流式请求 429 → 尚未推送增量，重试成功 =====");
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\ndata: [DONE]\n\n"));

        java.util.List<String> tokens = new java.util.ArrayList<>();
        ChatResponse response = newClient().chatStream(ChatContext.of("s", "u"), tokens::add);

        System.out.println("增量段=" + tokens + "，请求次数=" + server.getRequestCount());
        assertEquals(java.util.List.of("你好"), tokens);
        assertEquals("你好", response.content());
        assertEquals(2, server.getRequestCount());
        System.out.println("断言通过: 未推送增量的 429 可重试，重试后正常流式返回");
    }
}
