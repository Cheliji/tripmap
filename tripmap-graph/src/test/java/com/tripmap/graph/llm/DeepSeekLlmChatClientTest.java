package com.tripmap.graph.llm;

import com.tripmap.tool.deepseek.DeepSeekChatClient;
import com.tripmap.tool.deepseek.DeepSeekProperties;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DeepSeek 适配单测（M3 任务 3.1.3）
 *
 * <p>验证统一抽象到传输层的委托链路：prompt 原样透传、内容原样返回、
 * 鉴权头由传输层补齐。传输层自身的重试/错误口径已由
 * {@code DeepSeekChatClientTest}（tripmap-tool）覆盖，此处不重复。</p>
 */
class DeepSeekLlmChatClientTest {

    private MockWebServer server;
    private DeepSeekProperties properties;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        properties = new DeepSeekProperties();
        properties.setApiKey("test-key-123");
        properties.setBaseUrl(server.url("/").toString().replaceAll("/$", ""));
        properties.setChatReadTimeoutMs(1000);
        properties.setMaxRetries(0);
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void 适配委托_prompt透传与内容返回() throws Exception {
        System.out.println("===== 场景：LlmChatClient 统一入口 → DeepSeek 适配 → 传输层 =====");
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"choices\": [{\"message\": {\"content\": \"{\\\"ok\\\": true}\"}}]}"));

        LlmChatClient client = new DeepSeekLlmChatClient(
                new DeepSeekChatClient(DeepSeekChatClient.buildRestClient(properties), properties));
        String content = client.chat("系统提示-甲", "用户消息-乙");

        System.out.println("统一入口返回: " + content);
        assertEquals("{\"ok\": true}", content, "内容应原样返回，适配层不解析");

        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertEquals("/chat/completions", request.getPath());
        assertEquals("Bearer test-key-123", request.getHeader("Authorization"));
        String body = request.getBody().readUtf8();
        assertTrue(body.contains("系统提示-甲") && body.contains("用户消息-乙"), "prompt 应原样透传: " + body);
        System.out.println("断言通过: 路径/鉴权/prompt 透传均正确（供应商细节被关在适配层内）");
    }
}
