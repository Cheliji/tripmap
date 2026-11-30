package com.tripmap.common.llm;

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
 * 结构化输出封装单测（M3 任务 3.1.3）。
 *
 * <p>覆盖任务要求的三类异常路径：<b>非法 JSON、字段缺失、清单外 ID</b>，
 * 外加成功路径与 Markdown 围栏兼容。全部用脚本化桩 {@link StubChatClient}
 * 预制模型坏响应，不依赖真实 API。</p>
 *
 * <p>重试反馈以对话轮次回填（assistant 错误轮 + user 修正轮），
 * 用例同时断言消息序列结构（角色顺序、错误输出原样回填）。</p>
 */
class StructuredChatClientTest {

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

    /** 脚本化 LLM 桩：按队列依次返回预制响应，并记录每次调用的消息快照供断言 */
    static class StubChatClient implements ChatClient {
        private final Queue<String> responses = new ArrayDeque<>();
        private final List<List<ChatMessage>> calls = new ArrayList<>();

        StubChatClient(String... scripted) {
            responses.addAll(List.of(scripted));
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            // 调用时快照：上下文对象是活的（后续轮次会追加），断言需固定住当次状态
            calls.add(context.messages());
            String r = responses.poll();
            if (r == null) {
                throw new IllegalStateException("测试脚本耗尽：LLM 被多调了一次（重试次数口径有误）");
            }
            return new ChatResponse(r, "stub", "stub-model");
        }

        @Override
        public String supplier() {
            return "stub";
        }

        @Override
        public String model() {
            return "stub-model";
        }

        int callCount() {
            return calls.size();
        }

        /** 第 n 次调用（0 起）的消息列表快照 */
        List<ChatMessage> call(int n) {
            return calls.get(n);
        }

        /** 第 n 次调用的最后一条消息（重试场景即修正要求轮） */
        ChatMessage lastMessageOf(int n) {
            List<ChatMessage> msgs = calls.get(n);
            return msgs.get(msgs.size() - 1);
        }
    }

    @Test
    void 成功路径_契约注入prompt且白名单通过() {
        System.out.println("===== 场景：模型一次输出合格，直接通过 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_001\", \"poi_002\"], \"days\": 3, \"reason\": \"经典路线\"}");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("最终输出: poiIds=" + pick.poiIds() + " days=" + pick.days() + " reason=" + pick.reason());
        assertEquals(List.of("poi_001", "poi_002"), pick.poiIds());
        assertEquals(3, pick.days());
        assertEquals(1, stub.callCount(), "一次合格不应重试");

        List<ChatMessage> firstCall = stub.call(0);
        assertEquals(2, firstCall.size(), "首次调用应为 system + user 两轮");
        assertEquals(ChatMessage.Role.SYSTEM, firstCall.get(0).role());
        assertTrue(firstCall.get(0).content().contains("【输出契约】") && firstCall.get(0).content().contains("\"poiIds\""),
                "system 消息应注入 JSON Schema 输出契约（同源两用）");
        assertEquals(ChatMessage.Role.USER, firstCall.get(1).role());
        assertEquals(USER, firstCall.get(1).content(), "首次 user 消息应为原始输入，不带修正反馈");
        System.out.println("断言通过: Schema 已注入 system；消息=[system, user]；输出形状与 ID 均合法；调用 1 次");
    }

    @Test
    void 非法JSON_以对话轮次回填重试后成功() {
        System.out.println("===== 场景：模型首次返回闲聊文本（非法 JSON），错误轮+修正轮回填后自我修正 =====");
        String badOutput = "好的，为您推荐灵隐寺和西湖，三天行程非常充实！";
        StubChatClient stub = new StubChatClient(
                badOutput,
                "{\"poiIds\": [\"poi_001\", \"poi_002\"], \"days\": 3}");
        System.out.println("第 1 次模型返回(非法): " + badOutput);

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        List<ChatMessage> retryCall = stub.call(1);
        System.out.println("第 2 次调用消息序列: " + retryCall.stream().map(m -> m.role().name()).toList());
        System.out.println("修正轮内容首行: " + stub.lastMessageOf(1).content().lines().findFirst().orElse(""));
        System.out.println("最终输出: poiIds=" + pick.poiIds());

        assertEquals(2, stub.callCount());
        assertEquals(4, retryCall.size(), "重试调用应为 [system, user, assistant(错误轮), user(修正轮)] 四轮");
        assertEquals(List.of(ChatMessage.Role.SYSTEM, ChatMessage.Role.USER,
                ChatMessage.Role.ASSISTANT, ChatMessage.Role.USER),
                retryCall.stream().map(ChatMessage::role).toList());
        assertEquals(badOutput, retryCall.get(2).content(), "assistant 轮应原样回填模型的错误输出，供其对照自我修正");
        assertTrue(stub.lastMessageOf(1).content().contains("【修正要求】")
                        && stub.lastMessageOf(1).content().contains("不是合法 JSON"),
                "修正轮应携带解析失败的具体原因");
        System.out.println("断言通过: 错误输出以 assistant 轮回填，修正要求以 user 轮追加，模型自我修正后通过");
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
        assertEquals(6, stub.call(2).size(), "第 3 次调用消息应累积为 6 轮（2 初始 + 2×错误/修正）");
        System.out.println("断言通过: 调用 3 次后抛 400004 且 retryable=false；对话历史随重试正确累积");
    }

    @Test
    void 字段缺失_Schema拦截并反馈缺失字段名() {
        System.out.println("===== 场景：模型返回合法 JSON 但缺必填字段 days，Schema 机器裁决拦截 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_001\"]}",
                "{\"poiIds\": [\"poi_001\"], \"days\": 2}");
        System.out.println("第 1 次模型返回(缺字段): {\"poiIds\": [\"poi_001\"]}");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("修正轮含 days 的行: " + stub.lastMessageOf(1).content().lines()
                .filter(l -> l.contains("days")).findFirst().orElse("(未找到)"));
        System.out.println("最终输出: poiIds=" + pick.poiIds() + " days=" + pick.days());
        assertEquals(2, stub.callCount());
        assertTrue(stub.lastMessageOf(1).content().contains("days"), "修正轮应指明缺失字段名 days");
        assertEquals(2, pick.days());
        System.out.println("断言通过: 合法 JSON 但缺字段被本地 Schema 校验拦截");
    }

    @Test
    void 字段类型错误_Schema拦截() {
        System.out.println("===== 场景：days 给了字符串而非整数，Schema 类型裁决拦截 =====");
        StubChatClient stub = new StubChatClient(
                "{\"poiIds\": [\"poi_001\"], \"days\": \"三天\"}",
                "{\"poiIds\": [\"poi_001\"], \"days\": 3}");

        CandidatePick pick = new StructuredChatClient(stub).chatStructured(SYSTEM, USER, spec());

        System.out.println("修正轮含 days 的行: " + stub.lastMessageOf(1).content().lines()
                .filter(l -> l.contains("days")).findFirst().orElse("(未找到)"));
        assertEquals(3, pick.days());
        assertTrue(stub.lastMessageOf(1).content().contains("days")
                        && stub.lastMessageOf(1).content().contains("integer"),
                "修正轮应说明 days 应为 integer");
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

        System.out.println("修正轮含违规 ID 的行: " + stub.lastMessageOf(1).content().lines()
                .filter(l -> l.contains("poi_9527")).findFirst().orElse("(未找到)"));
        System.out.println("最终输出: poiIds=" + pick.poiIds());
        assertEquals(2, stub.callCount());
        assertTrue(stub.lastMessageOf(1).content().contains("poi_9527")
                        && stub.lastMessageOf(1).content().contains("清单外 ID"),
                "修正轮应点名违规 ID 并说明只允许清单内 ID");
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
        System.out.println("断言通过: 幻觉事实零放行（「事实全部来自工具」输出侧强制点）");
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
