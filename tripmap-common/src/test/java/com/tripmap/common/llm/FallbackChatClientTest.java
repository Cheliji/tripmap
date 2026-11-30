package com.tripmap.common.llm;

import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.result.ResultCode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LLM 降级链单测（M3 任务 3.1.3 降级能力）。
 *
 * <p>验证：首候选失败自动切换次候选、全部失败抛最后一个异常、单候选透传。</p>
 */
class FallbackChatClientTest {

    private static final ChatResponse OK = new ChatResponse("ok", "primary", "m1");

    /** 可脚本化桩：按调用次数依次抛异常或返回成功 */
    static class StubChatClient implements ChatClient {
        private final String name;
        private final boolean fail;
        private int calls;

        StubChatClient(String name, boolean fail) {
            this.name = name;
            this.fail = fail;
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            calls++;
            if (fail) {
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM, name, true);
            }
            return new ChatResponse(name + "-answer", name, name + "-model");
        }

        @Override
        public String supplier() {
            return name;
        }

        @Override
        public String model() {
            return name + "-model";
        }

        int calls() {
            return calls;
        }
    }

    @Test
    void 首候选失败自动降级到次候选() {
        System.out.println("===== 场景：DeepSeek 失败 → 自动降级硅基流动 =====");
        StubChatClient primary = new StubChatClient("DeepSeek", true);
        StubChatClient fallback = new StubChatClient("硅基流动", false);
        FallbackChatClient client = new FallbackChatClient(List.of(primary, fallback));

        ChatResponse response = client.chat(ChatContext.of("s", "u"));

        System.out.println("最终由 supplier=" + response.supplier() + " model=" + response.model() + " 完成");
        assertEquals("硅基流动", response.supplier());
        assertEquals("硅基流动-answer", response.content());
        assertEquals(1, primary.calls(), "首候选应只被调 1 次");
        assertEquals(1, fallback.calls(), "次候选被调 1 次");
        System.out.println("断言通过: 首候选失败即切换，不再重复尝试首候选");
    }

    @Test
    void 全部失败抛最后一个异常() {
        System.out.println("===== 场景：降级链全部失败 → 抛最后一个候选的异常 =====");
        StubChatClient primary = new StubChatClient("DeepSeek", true);
        StubChatClient fallback = new StubChatClient("硅基流动", true);
        FallbackChatClient client = new FallbackChatClient(List.of(primary, fallback));

        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> client.chat(ChatContext.of("s", "u")));

        System.out.println("最终异常 supplier=" + e.getSupplier() + " retryable=" + e.isRetryable());
        assertEquals("硅基流动", e.getSupplier(), "应抛出最后一个候选的异常");
        assertEquals(1, primary.calls());
        assertEquals(1, fallback.calls());
        System.out.println("断言通过: 每个候选各尝试 1 次后抛出最后异常");
    }

    @Test
    void 单候选透传() {
        System.out.println("===== 场景：单候选退化为透传 =====");
        StubChatClient only = new StubChatClient("DeepSeek", false);
        FallbackChatClient client = new FallbackChatClient(List.of(only));

        ChatResponse response = client.chat(ChatContext.of("s", "u"));

        assertEquals("DeepSeek", response.supplier());
        assertEquals(1, only.calls());
        assertEquals("DeepSeek", client.supplier());
        assertEquals("DeepSeek-model", client.model());
        System.out.println("断言通过: 单候选无降级，supplier/model 透传主候选");
    }

    @Test
    void 空降级链拒绝构造() {
        assertThrows(IllegalArgumentException.class, () -> new FallbackChatClient(List.of()));
    }
}
