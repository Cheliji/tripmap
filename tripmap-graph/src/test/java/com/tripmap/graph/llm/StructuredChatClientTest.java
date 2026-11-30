package com.tripmap.graph.llm;

import com.tripmap.common.exception.ExternalApiException;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 结构化输出封装单测（M3 任务 3.1.3）
 *
 * <p>覆盖任务要求的三类异常路径：<b>非法 JSON、字段缺失、清单外 ID</b>，
 * 外加成功路径与 Markdown 围栏兼容。全部用脚本化桩 {@link StubChatClient}
 * 预制模型坏响应，不依赖真实 API。</p>
 *
 * <p>按 AGENTS.md 测试定规：每个用例 System.out 打印场景/输入/中间反馈/最终输出，
 * console 输出可直接当演示看。</p>
 */
class StructuredChatClientTest {

    /** 示例输出契约（模拟候选筛选节点：选景点 + 天数 + 理由） */
    private static final String SCHEMA = """
            {
              "type": "object",
              "required": ["poiIds", "days"],
              "properties": {
                "poiIds": { "type": "array", "items": { "type": "string" } },
                "days":   { "type": "integer", "minimum": 1, "maximum": 7 },
                "reason": { "type": "string" }
              }
            }
            """;

    private static final String SYSTEM = "你是行程规划助手，从候选清单中挑选景点。";
    private static final String USER = "候选清单：poi_001 灵隐寺 / poi_002 西湖 / poi_003 西溪湿地，请选 2 个，玩 3 天。";
    private static final List<String> WHITELIST = List.of("poi_001", "poi_002", "poi_003");

    record CandidatePick(List<String> poiIds, int days, String reason) {
    }

    private static StructuredOutputSpec<CandidatePick> spec() {
        return StructuredOutputSpec.<CandidatePick>builder()
                .jsonSchema(SCHEMA)
                .type(CandidatePick.class)
                .idExtractor(CandidatePick::poiIds)
                .idWhitelist(WHITELIST)
                .maxRetries(2)
                .build();
    }

    /** 脚本化 LLM 桩：按队列依次返回预制响应，并记录每次调用的 prompt 供断言 */
    static class StubChatClient implements LlmChatClient {
        private final Queue<String> responses = new ArrayDeque<>();
        private final List<String> systemPrompts = new ArrayList<>();
        private final List<String> userMessages = new ArrayList<>();

        StubChatClient(String... scripted) {
            responses.addAll(List.of(scripted));
        }

        @Override
        public String chat(String systemPrompt, String userMessage) {
            systemPrompts.add(systemPrompt);
            userMessages.add(userMessage);
            String r = responses.poll();
            if (r == null) {
                throw new IllegalStateException("测试脚本耗尽：LLM 被多调了一次（重试次数口径有误）");
            }
            return r;
        }

        int callCount() {
            return systemPrompts.size();
        }
    }

    @Test
    void 成功路径_契约注入prompt且白名单通过() {
        System.out.println("===== 场景：模型一次输出合格，直接通过 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_001\", \"poi_002\"], \"days\": 3, \"reason\": \"经典路线\"}");
        System.out.println("模型返回: " + stub.callCount() + " 次调用前已预制 1 条合格响应");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("最终输出: poiIds=" + pick.poiIds() + " days=" + pick.days() + " reason=" + pick.reason());
        assertEquals(List.of("poi_001", "poi_002"), pick.poiIds());
        assertEquals(3, pick.days());
        assertEquals(1, stub.callCount(), "一次合格不应重试");
        assertTrue(stub.systemPrompts.get(0).contains("【输出契约】") && stub.systemPrompts.get(0).contains("\"poiIds\""),
                "system prompt 应注入 JSON Schema 输出契约（同源两用）");
        assertFalse(stub.userMessages.get(0).contains("【修正要求】"), "首次调用不应带修正反馈");
        System.out.println("断言通过: Schema 已注入 prompt；输出形状与 ID 均合法；调用 1 次");
    }

    @Test
    void 非法JSON_反馈重试后成功() {
        System.out.println("===== 场景：模型首次返回闲聊文本（非法 JSON），反馈重试后自我修正 =====");
        StubChatClient stub = new StubChatClient(
                "好的，为您推荐灵隐寺和西湖，三天行程非常充实！",
                "{\"poiIds\": [\"poi_001\", \"poi_002\"], \"days\": 3}");
        System.out.println("第 1 次模型返回(非法): 好的，为您推荐灵隐寺和西湖……");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("第 2 次模型返回(修正): " + stub.userMessages.get(1).split("【修正要求】")[1].trim().lines().findFirst().orElse(""));
        System.out.println("最终输出: poiIds=" + pick.poiIds());
        assertEquals(2, stub.callCount());
        String feedback = stub.userMessages.get(1);
        assertTrue(feedback.contains("【修正要求】") && feedback.contains("不是合法 JSON"),
                "重试请求应携带解析失败的具体原因反馈给模型: " + feedback);
        System.out.println("断言通过: 触发 1 次反馈重试，反馈含「不是合法 JSON」，修正后通过");
    }

    @Test
    void 非法JSON_重试耗尽抛外部服务异常() {
        System.out.println("===== 场景：模型连续 3 次返回非法 JSON，重试耗尽拒绝放行 =====");
        StubChatClient stub = new StubChatClient("不是JSON-1", "不是JSON-2", "不是JSON-3");

        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec()));

        System.out.println("最终异常: code=" + e.getCode() + " retryable=" + e.isRetryable() + " message=" + e.getMessage());
        assertEquals(3, stub.callCount(), "首次 + 2 次重试 = 3 次调用后耗尽");
        assertFalse(e.isRetryable(), "内容持续不合格属不可重试失败（区别于传输层 429/5xx）");
        assertEquals(400004, e.getCode(), "应归一化为外部服务-LLM 错误码");
        System.out.println("断言通过: 调用 3 次后抛 400004 且 retryable=false");
    }

    @Test
    void 字段缺失_Schema拦截并反馈缺失字段名() {
        System.out.println("===== 场景：模型返回合法 JSON 但缺必填字段 days，Schema 机器裁决拦截 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_001\"]}",
                "{\"poiIds\": [\"poi_001\"], \"days\": 2}");
        System.out.println("第 1 次模型返回(缺字段): {\"poiIds\": [\"poi_001\"]}");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("第 2 次重试反馈片段: " + stub.userMessages.get(1).lines()
                .filter(l -> l.contains("days")).findFirst().orElse("(未找到)"));
        System.out.println("最终输出: poiIds=" + pick.poiIds() + " days=" + pick.days());
        assertEquals(2, stub.callCount());
        assertTrue(stub.userMessages.get(1).contains("days"), "反馈应指明缺失字段名 days");
        assertEquals(2, pick.days());
        System.out.println("断言通过: 合法 JSON 但缺字段被本地 Schema 校验拦截（response_format 管不住的情形）");
    }

    @Test
    void 字段类型错误_Schema拦截() {
        System.out.println("===== 场景：days 给了字符串而非整数，Schema 类型裁决拦截 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_001\"], \"days\": \"三天\"}",
                "{\"poiIds\": [\"poi_001\"], \"days\": 3}");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("重试反馈片段: " + stub.userMessages.get(1).lines()
                .filter(l -> l.contains("days")).findFirst().orElse("(未找到)"));
        assertEquals(3, pick.days());
        assertTrue(stub.userMessages.get(1).contains("days") && stub.userMessages.get(1).contains("integer"),
                "反馈应说明 days 应为 integer");
        System.out.println("断言通过: 类型错误被拦截并反馈，修正后通过");
    }

    @Test
    void 清单外ID_拒绝并反馈违规ID() {
        System.out.println("===== 场景：模型幻觉出不存在的 poi_9527，回库校验直接拒绝 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_001\", \"poi_9527\"], \"days\": 3, \"reason\": \"幻觉景点\"}",
                "{\"poiIds\": [\"poi_001\", \"poi_003\"], \"days\": 3, \"reason\": \"全部来自候选清单\"}");
        System.out.println("第 1 次模型返回(含幻觉ID): poiIds=[poi_001, poi_9527]，白名单=" + WHITELIST);

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("第 2 次重试反馈: " + stub.userMessages.get(1).lines()
                .filter(l -> l.contains("poi_9527")).findFirst().orElse("(未找到)"));
        System.out.println("最终输出: poiIds=" + pick.poiIds());
        assertEquals(2, stub.callCount());
        assertTrue(stub.userMessages.get(1).contains("poi_9527") && stub.userMessages.get(1).contains("清单外 ID"),
                "反馈应点名违规 ID 并说明只允许清单内 ID");
        assertTrue(WHITELIST.containsAll(pick.poiIds()), "成功结果中的 ID 必须全部在白名单内");
        System.out.println("断言通过: 幻觉 ID 被拒绝且反馈点名，修正后输出 ID 全部合法");
    }

    @Test
    void 清单外ID_重试耗尽后幻觉ID绝不外泄() {
        System.out.println("===== 场景：模型执迷不悟连续输出幻觉 ID，重试耗尽后拒绝放行 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_9527\"], \"days\": 3}",
                "{\"poiIds\": [\"poi_9527\"], \"days\": 3}",
                "{\"poiIds\": [\"poi_9527\"], \"days\": 3}");

        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec()));

        System.out.println("最终异常: " + e.getMessage() + "（幻觉 ID poi_9527 未出现在任何成功返回中）");
        assertEquals(3, stub.callCount());
        assertEquals(400004, e.getCode());
        System.out.println("断言通过: 幻觉事实零放行（AGENTS.md「事实全部来自工具」输出侧强制点）");
    }

    @Test
    void markdown围栏_自动剥离后正常解析() {
        System.out.println("===== 场景：模型违规套了 ```json 围栏，兼容剥离后正常解析 =====");
        StubChatClient stub = new StubChatClient(
                "```json\n{\"poiIds\": [\"poi_002\"], \"days\": 1}\n```");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("最终输出: poiIds=" + pick.poiIds() + " days=" + pick.days());
        assertEquals(List.of("poi_002"), pick.poiIds());
        assertEquals(1, stub.callCount(), "围栏剥离属解析兼容，不应消耗重试次数");
        System.out.println("断言通过: 围栏剥离一次通过");
    }
}
