package com.tripmap.graph.node.background;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.node.intent.IntentCheckConfig;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.StateKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 背景收集节点单测（任务 3.4.5 的节点级部分，2026-12-01 决定：中断/恢复（3.4.3/3.4.4）延后，
 * 本类用「手工叠加 State 反复调 apply」模拟多轮补全，验证增量合并、代码校验、追问兜底与路由）。
 *
 * <p>Fake ChatClient 按「本轮文本」返回预置抽取 JSON，确定性覆盖：首轮缺项、多轮补全、
 * 用户改需求、非白名单城市、日期已过、预算越界、答非所问、空输入短路、非必填项累积。</p>
 */
class BackgroundCollectNodeTest {

    /** 固定「今天」= 2026-12-01（周二），保证「日期已过」类判定可复现 */
    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-12-01T04:00:00Z"), ZoneId.of("Asia/Shanghai"));

    private static final String JSON_ALL_NULL =
            "{\"adults\":null,\"children\":null,\"elders\":null,\"startDate\":null,\"endDate\":null,"
                    + "\"city\":null,\"budget\":null,\"preferences\":null,\"mustVisitSpots\":null,\"question\":%s}";

    /** 模拟用户改需求脚本（按本轮文本索引）的假客户端 */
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
                    .reduce((first, second) -> second)      // 最后一个 user 消息 = 本轮文本（重试轮除外）
                    .map(ChatMessage::content).orElse("");
            String json = script.getOrDefault(user, String.format(JSON_ALL_NULL, "null"));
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
    private BackgroundCollectNode node;
    /** 模拟图状态：节点返回的增量合并进来，user_answer 由测试在「恢复轮」注入 */
    private Map<String, Object> state;

    @BeforeEach
    void setUp() {
        fakeClient = new FakeChatClient(Map.ofEntries(
                // 首轮：只说了城市与天数（"三天"给不出具体日期，故日期为 null）
                Map.entry("帮我规划三天杭州游", String.format(JSON_ALL_NULL,
                        "\"想先确认下大概哪天出发、一共几位（有小朋友或老人同行吗）、大概想花多少预算？\"")
                        .replace("\"city\":null", "\"city\":\"杭州\"")),
                // 补全轮：人数 + 相对日期（下周末，按今天 2026-12-01 换算为 12-05~12-06）+ 预算
                Map.entry("我们两个大人带一个五岁小孩，下周末去，预算五千",
                        "{\"adults\":2,\"children\":1,\"elders\":null,\"startDate\":\"2026-12-05\","
                                + "\"endDate\":\"2026-12-06\",\"city\":null,\"budget\":5000,"
                                + "\"preferences\":null,\"mustVisitSpots\":null,\"question\":null}"),
                // 改需求轮：换日期 + 改预算，其余沿用
                Map.entry("改成五一假期去，预算八千",
                        "{\"adults\":null,\"children\":null,\"elders\":null,\"startDate\":\"2027-05-01\","
                                + "\"endDate\":\"2027-05-05\",\"city\":null,\"budget\":8000,"
                                + "\"preferences\":null,\"mustVisitSpots\":null,\"question\":null}"),
                // 非白名单城市（用户改口去北京）
                Map.entry("那还是去北京吧", String.format(JSON_ALL_NULL, "null")
                        .replace("\"city\":null", "\"city\":\"北京\"")),
                // 过去日期（模型抽到了已经过去的日期，代码必须丢弃）
                Map.entry("去年十二月初去杭州玩三天",
                        "{\"adults\":null,\"children\":null,\"elders\":null,\"startDate\":\"2025-12-01\","
                                + "\"endDate\":\"2025-12-03\",\"city\":\"杭州\",\"budget\":null,"
                                + "\"preferences\":null,\"mustVisitSpots\":null,"
                                + "\"question\":\"大概哪天出发、几位出行、预算多少呀？\"}"),
                // 预算越界（50 元）
                Map.entry("预算五十块",
                        "{\"adults\":2,\"children\":null,\"elders\":null,\"startDate\":null,\"endDate\":null,"
                                + "\"city\":\"杭州\",\"budget\":50,\"preferences\":null,\"mustVisitSpots\":null,"
                                + "\"question\":\"预算大概多少呢？\"}"),
                // 答非所问：什么都没抽到，LLM 也没给追问 → 必须走模板兜底
                Map.entry("还要带相机吗", String.format(JSON_ALL_NULL, "null")),
                // 偏好 + 必去景点（非必填）但日期缺失
                Map.entry("我和老婆想找个周末去杭州，预算三千，想去灵隐寺，喜欢安静一点",
                        "{\"adults\":2,\"children\":null,\"elders\":null,\"startDate\":null,\"endDate\":null,"
                                + "\"city\":\"杭州\",\"budget\":3000,\"preferences\":[\"喜欢安静一点\"],"
                                + "\"mustVisitSpots\":[\"灵隐寺\"],"
                                + "\"question\":\"周末出发具体是哪两天呀？确定下来我就开始帮你排～\"}")));
        node = new BackgroundCollectNode(new StructuredChatClient(fakeClient),
                new PromptStore(), IntentCheckConfig.mvpDefault(), FIXED_CLOCK);
        state = new HashMap<>();
    }

    /** 执行一轮：从当前 state 拷贝出快照调节点，把增量并回 state，并打印人读日志 */
    private Map<String, Object> run(String scene) {
        String answerText = String.valueOf(state.getOrDefault(StateKeys.USER_ANSWER, ""));
        String inputText = String.valueOf(state.getOrDefault(StateKeys.USER_INPUT, ""));
        String roundText = answerText.isBlank() ? inputText : answerText;

        int callsBefore = fakeClient.calls.get();
        Map<String, Object> update = node.apply(new OverAllState(new HashMap<>(state)));
        state.putAll(update);
        int llmCalls = fakeClient.calls.get() - callsBefore;

        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        System.out.println("---------- " + scene + " ----------");
        System.out.printf("%-16s | %s%n", "本轮文本", abbreviateText(roundText));
        System.out.printf("%-16s | %d%n", "LLM 调用次数", llmCalls);
        System.out.printf("%-16s | 人员=%s 日期=%s~%s 城市=%s 预算=%s%n", "合并后背景",
                "成人" + background.getAdults() + "/儿童" + background.getChildren() + "/老人" + background.getElders(),
                background.getStartDate(), background.getEndDate(), background.getCity(), background.getBudget());
        System.out.printf("%-16s | %s%n", "偏好/必去", background.getPreferences() + " / " + background.getMustVisitSpots());
        System.out.printf("%-16s | %d 天%n", "行程天数", BackgroundRules.dayCount(background));
        System.out.printf("%-16s | %s%n", "缺失必填", BackgroundRules.missingRequired(background, LocalDate.now(FIXED_CLOCK)));
        System.out.printf("%-16s | %s%n", "next_node", update.get(StateKeys.NEXT_NODE));
        System.out.printf("%-16s | %s%n", "追问回复", update.get(StateKeys.BACKGROUND_REPLY));
        return update;
    }

    /** 模拟用户回答（对应 3.4.4 恢复时 updateState 注入 user_answer） */
    private void answer(String text) {
        state.put(StateKeys.USER_ANSWER, text);
    }

    @Test
    void 首轮只说城市和天数_应追问日期人数预算且不前进() {
        state.put(StateKeys.USER_INPUT, "帮我规划三天杭州游");
        Map<String, Object> update = run("首轮-信息不足");

        assertEquals(BackgroundCollectNode.NEXT_SELF, update.get(StateKeys.NEXT_NODE));
        assertEquals(1, fakeClient.calls.get());
        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals("杭州", background.getCity());
        assertNull(background.getStartDate(), "只给天数不能编造具体日期");
        String reply = (String) update.get(StateKeys.BACKGROUND_REPLY);
        assertTrue(reply.contains("哪天出发"), "应复用 LLM 自然语言追问，实际：" + reply);
    }

    @Test
    void 第二轮补齐人数日期预算_应完备并路由候选筛选() {
        state.put(StateKeys.USER_INPUT, "帮我规划三天杭州游");
        run("多轮-第 1 轮");
        answer("我们两个大人带一个五岁小孩，下周末去，预算五千");
        Map<String, Object> update = run("多轮-第 2 轮补齐");

        assertEquals(BackgroundCollectNode.NEXT_CANDIDATES, update.get(StateKeys.NEXT_NODE));
        assertEquals("", update.get(StateKeys.BACKGROUND_REPLY), "完备后必须清空追问，防同 threadId 残留");
        assertEquals("", update.get(StateKeys.USER_ANSWER), "回答消费后置空串");
        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(2, background.getAdults());
        assertEquals(1, background.getChildren());
        assertEquals(LocalDate.parse("2026-12-05"), background.getStartDate());
        assertEquals(LocalDate.parse("2026-12-06"), background.getEndDate());
        assertEquals(new BigDecimal("5000"), background.getBudget());
        assertEquals("杭州", background.getCity(), "本轮未提城市，应沿用已收集值");
        assertEquals(2, BackgroundRules.dayCount(background));
    }

    @Test
    void 用户改需求_新日期与预算覆盖_其余字段沿用() {
        state.put(StateKeys.USER_INPUT, "帮我规划三天杭州游");
        run("改需求-第 1 轮");
        answer("我们两个大人带一个五岁小孩，下周末去，预算五千");
        run("改需求-第 2 轮");
        answer("改成五一假期去，预算八千");
        Map<String, Object> update = run("改需求-第 3 轮改口");

        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(BackgroundCollectNode.NEXT_CANDIDATES, update.get(StateKeys.NEXT_NODE));
        assertEquals(LocalDate.parse("2027-05-01"), background.getStartDate());
        assertEquals(LocalDate.parse("2027-05-05"), background.getEndDate());
        assertEquals(new BigDecimal("8000"), background.getBudget());
        assertEquals(2, background.getAdults(), "未改口字段应沿用");
        assertEquals(1, background.getChildren());
    }

    @Test
    void 非白名单城市_不落库且追问引导回支持城市() {
        state.put(StateKeys.USER_INPUT, "帮我规划三天杭州游");
        run("改城市-第 1 轮");
        answer("那还是去北京吧");
        Map<String, Object> update = run("改城市-第 2 轮去北京");

        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(BackgroundCollectNode.NEXT_SELF, update.get(StateKeys.NEXT_NODE));
        assertNull(background.getCity(), "白名单外城市不得写入背景");
        String reply = (String) update.get(StateKeys.BACKGROUND_REPLY);
        assertTrue(reply.contains("杭州") && reply.contains("北京"), "追问应说明仅支持范围，实际：" + reply);
    }

    @Test
    void 日期已过_代码丢弃日期并追问() {
        state.put(StateKeys.USER_INPUT, "去年十二月初去杭州玩三天");
        Map<String, Object> update = run("非法-过去日期");

        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(BackgroundCollectNode.NEXT_SELF, update.get(StateKeys.NEXT_NODE));
        assertNull(background.getStartDate());
        assertNull(background.getEndDate());
        String reply = (String) update.get(StateKeys.BACKGROUND_REPLY);
        assertTrue(reply.contains("过去"), "应给出丢弃原因，实际：" + reply);
        assertTrue(reply.contains("哪两天") || reply.contains("出发"), "仍应保留 LLM 追问，实际：" + reply);
    }

    @Test
    void 预算越界_代码丢弃并说明区间() {
        state.put(StateKeys.USER_INPUT, "预算五十块");
        Map<String, Object> update = run("非法-预算越界");

        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(BackgroundCollectNode.NEXT_SELF, update.get(StateKeys.NEXT_NODE));
        assertNull(background.getBudget());
        String reply = (String) update.get(StateKeys.BACKGROUND_REPLY);
        assertTrue(reply.contains("100") && reply.contains("100000"), "应说明预算区间，实际：" + reply);
    }

    @Test
    void 答非所问_LLM未给追问时走模板兜底() {
        state.put(StateKeys.USER_INPUT, "还要带相机吗");
        Map<String, Object> update = run("异常-答非所问");

        assertEquals(BackgroundCollectNode.NEXT_SELF, update.get(StateKeys.NEXT_NODE));
        String reply = (String) update.get(StateKeys.BACKGROUND_REPLY);
        assertTrue(reply.contains("人员构成") && reply.contains("预算"), "模板应列出缺失项，实际：" + reply);
    }

    @Test
    void 空输入短路_不调LLM直接追问() {
        Map<String, Object> update = run("异常-空输入");

        assertEquals(0, fakeClient.calls.get(), "空输入不应消耗 LLM 调用");
        assertEquals(BackgroundCollectNode.NEXT_SELF, update.get(StateKeys.NEXT_NODE));
        assertFalse(((String) update.get(StateKeys.BACKGROUND_REPLY)).isEmpty());
    }

    @Test
    void 偏好与必去景点非必填_不影响完备性判断() {
        state.put(StateKeys.USER_INPUT, "我和老婆想找个周末去杭州，预算三千，想去灵隐寺，喜欢安静一点");
        Map<String, Object> update = run("非必填-偏好与必去");

        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(BackgroundCollectNode.NEXT_SELF, update.get(StateKeys.NEXT_NODE), "日期仍缺，不得前进");
        assertEquals(java.util.List.of("喜欢安静一点"), background.getPreferences());
        assertEquals(java.util.List.of("灵隐寺"), background.getMustVisitSpots());
        assertTrue(BackgroundRules.missingRequired(background, LocalDate.now(FIXED_CLOCK)).size() == 1,
                "唯一缺失应为日期区间");
    }

    @Test
    void 非必填项跨轮累积_后续轮不清空历史偏好() {
        state.put(StateKeys.USER_INPUT, "我和老婆想找个周末去杭州，预算三千，想去灵隐寺，喜欢安静一点");
        run("累积-第 1 轮");
        answer("改成五一假期去，预算八千");
        Map<String, Object> update = run("累积-第 2 轮改日期");

        BackgroundSchema background = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(BackgroundCollectNode.NEXT_CANDIDATES, update.get(StateKeys.NEXT_NODE));
        assertEquals(java.util.List.of("喜欢安静一点"), background.getPreferences());
        assertEquals(java.util.List.of("灵隐寺"), background.getMustVisitSpots());
        assertEquals(new BigDecimal("8000"), background.getBudget());
    }

    private static String abbreviateText(String text) {
        return text.length() <= 60 ? text : text.substring(0, 60) + "…";
    }
}
