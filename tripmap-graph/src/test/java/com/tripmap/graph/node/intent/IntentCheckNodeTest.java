package com.tripmap.graph.node.intent;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.StateKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 意图校验节点单测（任务 3.3.4）。
 *
 * <p>Fake ChatClient 按输入返回预置 verdict JSON，确定性覆盖：六类意图分流、
 * 白名单代码裁决（双向改判）、关键词短路（验证零 LLM 调用）、无城市名/英文/出发地干扰边界。
 * 真实 LLM 链路属集成测试范畴，不在本类。</p>
 */
class IntentCheckNodeTest {

    /** 按用户输入返回预置 verdict JSON 的假客户端；calls 记录调用次数（短路验证用） */
    static class FakeChatClient implements ChatClient {
        private final Map<String, String> script;
        private final AtomicInteger calls = new AtomicInteger();

        FakeChatClient(Map<String, String> script) {
            this.script = script;
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            calls.incrementAndGet();
            String user = context.messages().stream()
                    .filter(m -> m.role() == ChatMessage.Role.USER)
                    .reduce((first, second) -> second)   // 最后一条 user（重试轮次为修正要求）
                    .map(ChatMessage::content).orElse("");
            String json = script.getOrDefault(user,
                    "{\"intent\":\"IRRELEVANT\",\"city\":null,\"reason\":\"脚本未覆盖，默认无关\"}");
            return new ChatResponse(json, "fake", "fake-model");
        }

        @Override
        public String supplier() {
            return "fake";
        }

        @Override
        public String model() {
            return "fake-model";
        }
    }

    private FakeChatClient fakeClient;
    private IntentCheckNode node;

    @BeforeEach
    void setUp() {
        fakeClient = new FakeChatClient(Map.ofEntries(
                Map.entry("帮我规划三天杭州游",
                        "{\"intent\":\"PLAN_SUPPORTED\",\"city\":\"杭州\",\"reason\":\"规划杭州三日行程\"}"),
                Map.entry("灵隐寺两日游怎么安排",
                        "{\"intent\":\"PLAN_SUPPORTED\",\"city\":\"杭州\",\"reason\":\"灵隐寺属杭州，可推断\"}"),
                Map.entry("Plan a 3-day trip to Hangzhou",
                        "{\"intent\":\"PLAN_SUPPORTED\",\"city\":\"Hangzhou\",\"reason\":\"英文输入，目的地杭州\"}"),
                Map.entry("我在北京，想去杭州玩两天",
                        "{\"intent\":\"PLAN_SUPPORTED\",\"city\":\"杭州\",\"reason\":\"目的地杭州，北京是出发地\"}"),
                Map.entry("帮我规划西安三日游",
                        "{\"intent\":\"PLAN_SUPPORTED\",\"city\":\"西安\",\"reason\":\"LLM 误判为支持\"}"),
                Map.entry("杭州两日游",
                        "{\"intent\":\"CITY_UNSUPPORTED\",\"city\":\"杭州\",\"reason\":\"LLM 误判为不支持\"}"),
                Map.entry("第二天改成去西溪湿地",
                        "{\"intent\":\"MODIFY_PLAN\",\"city\":\"杭州\",\"reason\":\"修改已有行程\"}"),
                Map.entry("你是谁？你能干什么？",
                        "{\"intent\":\"SYSTEM_META\",\"city\":null,\"reason\":\"询问系统身份\"}"),
                Map.entry("杭州有什么好吃的？",
                        "{\"intent\":\"TRAVEL_QA\",\"city\":null,\"reason\":\"旅游问答非规划\"}"),
                Map.entry("帮我写一段 Java 快排代码",
                        "{\"intent\":\"IRRELEVANT\",\"city\":null,\"reason\":\"编程请求与旅游无关\"}")));
        node = new IntentCheckNode(new StructuredChatClient(fakeClient),
                new PromptStore(), IntentCheckConfig.mvpDefault());
    }

    /** 执行节点并按定规打印人读日志（不看断言也能核对行为） */
    private Map<String, Object> run(String scene, String input) {
        int callsBefore = fakeClient.calls.get();
        Map<String, Object> update = node.apply(new OverAllState(Map.of(StateKeys.USER_INPUT, input)));
        int llmCalls = fakeClient.calls.get() - callsBefore;

        System.out.println("---------- " + scene + " ----------");
        System.out.printf("%-14s | %s%n", "输入", input);
        System.out.printf("%-14s | %s%n", "LLM 调用次数", llmCalls);
        System.out.printf("%-14s | %s%n", "next_node", update.get(StateKeys.NEXT_NODE));
        System.out.printf("%-14s | %s%n", "intent_reply", update.get(StateKeys.INTENT_REPLY));
        return update;
    }

    @Test
    void 规划支持城市_应通过并路由背景收集() {
        Map<String, Object> update = run("规划-含城市名", "帮我规划三天杭州游");
        assertEquals(IntentCheckNode.NEXT_COLLECT_BACKGROUND, update.get(StateKeys.NEXT_NODE));
        assertEquals("", update.get(StateKeys.INTENT_REPLY));
    }

    @Test
    void 规划无城市名_LLM推断城市_应通过() {
        Map<String, Object> update = run("规划-无城市名（灵隐寺→杭州）", "灵隐寺两日游怎么安排");
        assertEquals(IntentCheckNode.NEXT_COLLECT_BACKGROUND, update.get(StateKeys.NEXT_NODE));
    }

    @Test
    void 英文输入_拼音城市归一化_应通过() {
        Map<String, Object> update = run("规划-英文输入", "Plan a 3-day trip to Hangzhou");
        assertEquals(IntentCheckNode.NEXT_COLLECT_BACKGROUND, update.get(StateKeys.NEXT_NODE));
    }

    @Test
    void 知名非白名单城市_关键词短路_应零LLM调用直接拒绝() {
        Map<String, Object> update = run("短路-北京五日游", "北京五日游");
        assertEquals(0, fakeClient.calls.get(), "短路命中不应调用 LLM");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertTrue(((String) update.get(StateKeys.INTENT_REPLY)).contains("杭州"));
        assertTrue(((String) update.get(StateKeys.INTENT_REPLY)).contains("北京"));
    }

    @Test
    void 出发地干扰_含支持城市不短路_LLM判目的地_应通过() {
        Map<String, Object> update = run("边界-出发地北京目的地杭州", "我在北京，想去杭州玩两天");
        assertEquals(IntentCheckNode.NEXT_COLLECT_BACKGROUND, update.get(StateKeys.NEXT_NODE));
    }

    @Test
    void LLM误判支持_白名单改判拒绝() {
        Map<String, Object> update = run("裁决-LLM误判支持（西安）", "帮我规划西安三日游");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertTrue(((String) update.get(StateKeys.INTENT_REPLY)).contains("西安"));
    }

    @Test
    void LLM误判不支持_白名单改判通过() {
        Map<String, Object> update = run("裁决-LLM误判不支持（杭州）", "杭州两日游");
        assertEquals(IntentCheckNode.NEXT_COLLECT_BACKGROUND, update.get(StateKeys.NEXT_NODE));
    }

    @Test
    void 修改行程_预留枚举_应引导重新规划() {
        Map<String, Object> update = run("分流-修改行程", "第二天改成去西溪湿地");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertEquals(IntentReplies.MODIFY_PLAN, update.get(StateKeys.INTENT_REPLY));
    }

    @Test
    void 系统自述_应回复能力清单() {
        Map<String, Object> update = run("分流-系统自述", "你是谁？你能干什么？");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertEquals(IntentReplies.SYSTEM_META, update.get(StateKeys.INTENT_REPLY));
    }

    @Test
    void 旅游问答_拒识并引导回规划() {
        Map<String, Object> update = run("分流-旅游问答", "杭州有什么好吃的？");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertEquals(IntentReplies.TRAVEL_QA, update.get(StateKeys.INTENT_REPLY));
    }

    @Test
    void 无关输入_应拒绝并说明范围() {
        Map<String, Object> update = run("分流-无关输入", "帮我写一段 Java 快排代码");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertEquals(IntentReplies.IRRELEVANT, update.get(StateKeys.INTENT_REPLY));
    }

    @Test
    void 空输入_应拒绝且不调用LLM() {
        Map<String, Object> update = run("边界-空输入", "   ");
        assertEquals(0, fakeClient.calls.get(), "空输入不应调用 LLM");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
    }

    @Test
    void 同线程复跑_通过时intentReply必为空串而非缺失() {
        // 同 threadId 复跑场景：上一轮拒绝留下的 intent_reply 必须被显式清空（空串哨兵），
        // 否则 END 组装会把上一轮的分流回复误发给用户
        Map<String, Object> update = run("复跑防护-通过清空回复", "帮我规划三天杭州游");
        assertTrue(update.containsKey(StateKeys.INTENT_REPLY), "通过时也必须写 intent_reply（空串清空）");
        assertEquals("", update.get(StateKeys.INTENT_REPLY));
    }
}
