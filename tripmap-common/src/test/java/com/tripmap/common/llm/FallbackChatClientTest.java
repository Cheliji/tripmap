package com.tripmap.common.llm;

import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.result.ResultCode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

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

    // ===================== 流式降级（3.10.4） =====================

    /** 流式桩：可脚本化“推送前失败”与“推送后失败” */
    static class StreamingStub implements ChatClient {
        private final String name;
        private final boolean failBeforeEmit;
        private final boolean failAfterEmit;
        private int calls;

        StreamingStub(String name, boolean failBeforeEmit, boolean failAfterEmit) {
            this.name = name;
            this.failBeforeEmit = failBeforeEmit;
            this.failAfterEmit = failAfterEmit;
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            throw new UnsupportedOperationException("本桩只测流式");
        }

        @Override
        public ChatResponse chatStream(ChatContext context, Consumer<String> onToken) {
            calls++;
            if (failBeforeEmit) {
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM, name, true);
            }
            onToken.accept(name + "-");
            if (failAfterEmit) {
                throw new ExternalApiException(ResultCode.EXTERNAL_LLM, name, true);
            }
            onToken.accept("answer");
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
    void 流式首候选推送前失败_切换次候选() {
        System.out.println("===== 场景：流式首候选未推送即失败 → 切换次候选续流 =====");
        StreamingStub primary = new StreamingStub("DeepSeek", true, false);
        StreamingStub fallback = new StreamingStub("硅基流动", false, false);
        FallbackChatClient client = new FallbackChatClient(List.of(primary, fallback));

        List<String> tokens = new ArrayList<>();
        ChatResponse response = client.chatStream(ChatContext.of("s", "u"), tokens::add);

        System.out.println("最终 supplier=" + response.supplier() + "，增量段=" + tokens
                + "，聚合=" + String.join("", tokens));
        assertEquals("硅基流动", response.supplier());
        assertEquals(List.of("硅基流动-", "answer"), tokens);
        assertEquals(1, primary.calls());
        assertEquals(1, fallback.calls());
        System.out.println("断言通过: 未推送任何增量时允许切换候选，增量无重复");
    }

    @Test
    void 流式首候选推送后失败_不可回退直接抛出() {
        System.out.println("===== 场景：流式首候选已推送增量后失败 → 不可回退重播 =====");
        StreamingStub primary = new StreamingStub("DeepSeek", false, true);
        StreamingStub fallback = new StreamingStub("硅基流动", false, false);
        FallbackChatClient client = new FallbackChatClient(List.of(primary, fallback));

        List<String> tokens = new ArrayList<>();
        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> client.chatStream(ChatContext.of("s", "u"), tokens::add));

        System.out.println("已推送增量=" + tokens + "，异常 supplier=" + e.getSupplier()
                + "，次候选调用次数=" + fallback.calls());
        assertEquals(List.of("DeepSeek-"), tokens);
        assertEquals("DeepSeek", e.getSupplier());
        assertEquals(0, fallback.calls(), "已推送增量后不得切换候选（否则前端会收到重复内容）");
        System.out.println("断言通过: 增量已推送即不可回退，保持供应商一致并交由上层整段重生成");
    }
}
