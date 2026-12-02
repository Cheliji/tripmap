package com.tripmap.graph.node.eval;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.graph.eval.EvalConfig;
import com.tripmap.graph.eval.EvalIssue;
import com.tripmap.graph.eval.HardCheckResult;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.EvalResult;
import com.tripmap.graph.state.FixHint;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.poi.PoiSearchOutput;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评测节点单测（任务 3.11.5）。
 *
 * <p>构造五类硬校验失败数据各一（预算 / 日期 / 开放时间 / 通勤 / 实体），验证
 * <b>路由到正确节点且不重跑无关节点</b>：节点返回值里 {@code next_node} 只能有一个目标，
 * 且硬校验未过时零 LLM 调用（{@code fake.totalCalls == 0}）——既证明没整轮重跑，
 * 也证明没触发软评分。另覆盖软评分通过 / 不达标 / 重试超限三条路径。</p>
 *
 * <p>阈值固定 {@link EvalConfig#mvpDefault()}：相邻 ≤40 分、占比 ≤30%、
 * 餐饮 100 元/人·日、市内交通 0.5 元/人·分、软评分达标 3.0、重试上限 3 次。
 * 按 AGENTS.md 定规输出人读日志。</p>
 */
class EvalNodeTest {

    /** 行程窗口：2026-12-05（周六）/ 2026-12-06（周日） */
    private static final LocalDate SAT = LocalDate.parse("2026-12-05");
    private static final LocalDate SUN = LocalDate.parse("2026-12-06");

    /** Fake LLM：按提问次数分派响应；硬校验失败用例里被调用即视为缺陷 */
    static class FakeChatClient implements ChatClient {
        private final BiFunction<String, Integer, String> responder;
        final List<String> userMessages = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger totalCalls = new AtomicInteger();

        FakeChatClient(BiFunction<String, Integer, String> responder) {
            this.responder = responder;
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            totalCalls.incrementAndGet();
            String first = context.messages().stream()
                    .filter(m -> m.role() == ChatMessage.Role.USER)
                    .findFirst().map(ChatMessage::content).orElse("");
            userMessages.add(first);
            return new ChatResponse(responder.apply(first, totalCalls.get()), "fake", "fake-model");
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

    private EvalNode newNode(FakeChatClient fake, PoiExistenceChecker checker) {
        SoftScoreJudge judge = new SoftScoreJudge(new StructuredChatClient(fake), new PromptStore());
        return new EvalNode(judge, checker, EvalConfig.mvpDefault());
    }

    // ===================== 测试数据构造 =====================

    private static BackgroundSchema background(LocalDate start, LocalDate end, String budget) {
        return BackgroundSchema.builder()
                .adults(2).children(0).elders(0)
                .startDate(start).endDate(end)
                .city("杭州")
                .budget(new BigDecimal(budget))
                .preferences(List.of("文化深度", "想看夜景"))
                .mustVisitSpots(List.of())
                .build();
    }

    /** open_hours：仅周六给定时段/闭馆，其余天 null（未知不参与硬约束） */
    private static String openHoursSat(String satJson) {
        return "{\"mon\":null,\"tue\":null,\"wed\":null,\"thu\":null,\"fri\":null,"
                + "\"sat\":" + satJson + ",\"sun\":null}";
    }

    private static PoiCandidate poi(long id, String name, String openHours, String ticketPrice) {
        return PoiCandidate.builder()
                .id(id).name(name).district("西湖区")
                .category("人文古迹")
                .tags(List.of())
                .ticketPrice(ticketPrice == null ? null : new BigDecimal(ticketPrice))
                .openHours(openHours)
                .build();
    }

    private static ItineraryTimeline.Stop stop(int seq, long poiId, String name,
                                              LocalTime arrive, LocalTime depart,
                                              int playMinutes, Integer commutePrevMinutes) {
        return ItineraryTimeline.Stop.builder()
                .seq(seq).poiId(poiId).poiName(name)
                .arriveTime(arrive).departTime(depart)
                .playDurationMinutes(playMinutes)
                .commutePrevMinutes(commutePrevMinutes)
                .waitMinutes(0)
                .build();
    }

    private static ItineraryTimeline.DayTimeline day(int daySeq, LocalDate date,
                                                    List<ItineraryTimeline.Stop> stops,
                                                    List<Long> substitutes) {
        int commute = stops.stream()
                .map(ItineraryTimeline.Stop::getCommutePrevMinutes)
                .filter(java.util.Objects::nonNull)
                .mapToInt(Integer::intValue)
                .sum();
        return ItineraryTimeline.DayTimeline.builder()
                .daySeq(daySeq).date(date)
                .areaSummary("西湖区")
                .totalCommuteMinutes(commute)
                .substitutePoiIds(substitutes == null ? List.of() : substitutes)
                .stops(stops)
                .violations(List.of())
                .build();
    }

    private static ItineraryTimeline timeline(ItineraryTimeline.DayTimeline... days) {
        return ItineraryTimeline.builder().days(List.of(days)).build();
    }

    private static GuideContent guide() {
        return GuideContent.builder()
                .cityOverview("杭州以湖山风光与南宋遗韵闻名[1]。")
                .days(List.of(GuideContent.DayGuide.builder()
                        .daySeq(1).date(SAT).title("第 1 天（2026-12-05 周六）")
                        .text("上午游西溪湿地，随后前往灵隐寺。").build()))
                .notices("灵隐寺香花券需另行购买[1]，出行前请再次核实。")
                .text("## 城市概览\n杭州以湖山风光闻名[1]。\n\n## 行程安排\n"
                        + "### 第 1 天（2026-12-05 周六）\n上午游西溪湿地，随后前往灵隐寺。\n\n"
                        + "## 注意事项\n灵隐寺香花券需另行购买[1]，出行前请再次核实。")
                .sources(List.of(GuideContent.GuideSource.builder()
                        .index(1).title("杭州旅游").url("https://example.com/hz").build()))
                .removedSentences(List.of())
                .factsDegraded(false)
                .build();
    }

    private static Map<String, Object> state(BackgroundSchema background,
                                             ItineraryTimeline timeline,
                                             List<PoiCandidate> candidates,
                                             GuideContent guide,
                                             int retryCount) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put(StateKeys.BACKGROUND, background);
        state.put(StateKeys.TIMELINE, timeline);
        state.put(StateKeys.CANDIDATES, PoiSearchOutput.builder()
                .candidates(candidates).poolSize(candidates.size()).build());
        state.put(StateKeys.GUIDE, guide);
        state.put(StateKeys.RETRY_COUNT, retryCount);
        return state;
    }

    // ===================== 断言/日志辅助 =====================

    private static EvalResult eval(Map<String, Object> update) {
        EvalResult result = (EvalResult) update.get(StateKeys.EVAL);
        assertNotNull(result, "eval 必须写入 State");
        return result;
    }

    private static FixHint fixHint(Map<String, Object> update) {
        Object value = update.get(StateKeys.FIX_HINT);
        return value instanceof FixHint hint ? hint : null;
    }

    private static String issuesText(EvalResult result) {
        return result.getIssues() == null ? "无"
                : result.getIssues().stream()
                .map(i -> i.getType().name() + "：" + i.getDetail())
                .collect(Collectors.joining(" / "));
    }

    /** 人读报告：五项硬校验 + 判定 + 路由 + 问题清单 */
    private static void print(String scenario, Map<String, Object> update, int llmCalls) {
        EvalResult result = eval(update);
        System.out.println("\n  ---- " + scenario + " ----");
        System.out.printf("  %-12s %-6s %s%n", "硬校验项", "结论", "计算摘要");
        String[] marks = {"①", "②", "③", "④", "⑤"};
        List<HardCheckResult> checks = result.getHardChecks();
        for (int i = 0; i < checks.size(); i++) {
            HardCheckResult check = checks.get(i);
            System.out.printf("  %-12s %-6s %s%n",
                    marks[i] + check.getType().getLabel(),
                    check.isPassed() ? "通过" : "未通过",
                    check.getDetail());
            check.getViolations().forEach(v -> System.out.println("      ✗ " + v));
        }
        System.out.printf("  判定：passed=%s，hardChecksPassed=%s，softScore=%s，bestEffort=%s，重试=%d%n",
                result.isPassed(), result.isHardChecksPassed(),
                result.getSoftScore() == null ? "未评分" : result.getSoftScore().toPlainString(),
                result.isBestEffort(), result.getRetryCount());
        System.out.println("  问题清单：" + issuesText(result));
        System.out.println("  未解决问题：" + (result.getUnresolvedIssues() == null || result.getUnresolvedIssues().isEmpty()
                ? "无"
                : result.getUnresolvedIssues().stream()
                .map(i -> i.getType().name() + "：" + i.getDetail())
                .collect(Collectors.joining(" / "))));
        FixHint hint = fixHint(update);
        System.out.println("  next_node=" + update.get(StateKeys.NEXT_NODE)
                + "，retry_count=" + update.get(StateKeys.RETRY_COUNT)
                + "，fix_hint=" + (hint == null || hint.getType() == null ? "无" : hint.getType()
                + "（" + hint.getHint() + "）"));
        System.out.println("  LLM 调用：" + llmCalls + " 次");
    }

    // ===================== 用例：五项硬校验失败各一 =====================

    @Test
    void 硬校验_预算加总超支_回候选筛选且零LLM调用() {
        System.out.println("""

                ========== 场景：3.11.1 校验 #1 预算加总超支（2 人 1 天，门票 150 元 / 预算 300 元） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("硬校验未过不应调用 LLM");
        });
        List<PoiCandidate> candidates = List.of(
                poi(101, "西溪湿地", null, "120"),
                poi(102, "灵隐寺", null, "30"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(11, 30), 150, 0),
                stop(2, 102, "灵隐寺", LocalTime.of(11, 50), LocalTime.of(13, 30), 100, 20)), List.of()));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SAT, "300"), timeline, candidates, guide(), 0)));
        print("预算超支：150 门票 + 200 餐饮 + 20 交通 = 370 > 300", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertFalse(result.isHardChecksPassed());
        assertFalse(result.isPassed());
        assertEquals("filter_candidates", update.get(StateKeys.NEXT_NODE), "预算问题 → 候选筛选节点");
        FixHint hint = fixHint(update);
        assertNotNull(hint);
        assertEquals(FixHint.TYPE_BUDGET, hint.getType());
        assertTrue(hint.getHint().contains("超出目的地预算"));
        assertEquals(1, update.get(StateKeys.RETRY_COUNT));
        assertEquals(0, fake.totalCalls.get(), "硬校验未过：零 LLM 调用（证明未重跑无关节点）");
        // 只回退一个节点：通勤/开放时间/日期/实体问题均不存在，问题清单仅一条 BUDGET
        assertEquals(List.of("BUDGET"),
                result.getIssues().stream().map(i -> i.getType().name()).toList());
    }

    @Test
    void 硬校验_日期覆盖不一致_不可修复_输出当前最优() {
        System.out.println("""

                ========== 场景：3.11.1 校验 #2 日期覆盖（背景 2 天，时间线只有 1 天） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("硬校验未过不应调用 LLM");
        });
        List<PoiCandidate> candidates = List.of(poi(101, "西溪湿地", null, "50"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(11, 30), 150, 0)), List.of()));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SUN, "5000"), timeline, candidates, guide(), 0)));
        print("日期覆盖：期望 2 天，实际 1 天（缺少周日行程）", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertFalse(result.isHardChecksPassed());
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE), "日期覆盖问题无节点可修 → END");
        assertTrue(result.isBestEffort(), "不可修复直接输出当前最优");
        assertEquals(List.of("DATE_COVERAGE"),
                result.getUnresolvedIssues().stream().map(i -> i.getType().name()).toList());
        assertNull(fixHint(update).getType(), "不可修复不应写修复提示");
        assertEquals(0, fake.totalCalls.get());
    }

    @Test
    void 硬校验_开放时间冲突_回候选筛选启用替补() {
        System.out.println("""

                ========== 场景：3.11.1 校验 #3 开放时间冲突（周六闭馆仍被排入） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("硬校验未过不应调用 LLM");
        });
        List<PoiCandidate> candidates = List.of(
                poi(301, "浙江美术馆", openHoursSat("[]"), "0"),
                poi(302, "长桥公园", openHoursSat("[{\"open\":\"09:00\",\"close\":\"17:00\"}]"), "0"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 301, "浙江美术馆", LocalTime.of(9, 0), LocalTime.of(11, 0), 120, 0),
                stop(2, 302, "长桥公园", LocalTime.of(11, 20), LocalTime.of(13, 20), 120, 20)), List.of(901L, 902L)));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SAT, "5000"), timeline, candidates, guide(), 0)));
        print("开放时间：301 周六确定闭馆，当日替补 901/902 可换入", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertFalse(result.isHardChecksPassed());
        assertEquals("filter_candidates", update.get(StateKeys.NEXT_NODE), "开放时间问题 → 候选筛选（启用替补）");
        FixHint hint = fixHint(update);
        assertEquals(FixHint.TYPE_SUBSTITUTE, hint.getType());
        assertEquals(List.of(901L, 902L), hint.getSubstitutePoiIds(), "替补清单来自时间线当日替补");
        assertTrue(hint.getHint().contains("确定闭馆"));
        assertEquals(0, fake.totalCalls.get());
    }

    @Test
    void 硬校验_通勤超时_回聚类并带禁配对() {
        System.out.println("""

                ========== 场景：3.11.1 校验 #4 通勤超时（相邻 55 分钟 > 上限 40） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("硬校验未过不应调用 LLM");
        });
        List<PoiCandidate> candidates = List.of(
                poi(101, "西溪湿地", null, "0"),
                poi(102, "灵隐寺", null, "0"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(10, 30), 90, 0),
                stop(2, 102, "灵隐寺", LocalTime.of(11, 25), LocalTime.of(12, 55), 90, 55)), List.of()));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SAT, "5000"), timeline, candidates, guide(), 0)));
        print("通勤：101→102 共 55 分钟，超上限 40 分钟", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertFalse(result.isHardChecksPassed());
        assertEquals("cluster", update.get(StateKeys.NEXT_NODE), "通勤问题 → 聚类节点重解");
        FixHint hint = fixHint(update);
        assertEquals(FixHint.TYPE_FORBIDDEN_PAIRS, hint.getType());
        assertEquals(List.of("101:102"), hint.getForbiddenPairIds(), "禁配表回灌聚类（idA:idB）");
        assertEquals(0, fake.totalCalls.get());
    }

    @Test
    void 硬校验_实体不存在_不可修复() {
        System.out.println("""

                ========== 场景：3.11.1 校验 #5 实体存在性（102 不在库/状态异常） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("硬校验未过不应调用 LLM");
        });
        List<PoiCandidate> candidates = List.of(
                poi(101, "西溪湿地", null, "0"),
                poi(102, "灵隐寺", null, "0"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(10, 30), 90, 0),
                stop(2, 102, "灵隐寺", LocalTime.of(10, 50), LocalTime.of(12, 20), 90, 20)), List.of()));
        // 库里只有 101 状态正常
        PoiExistenceChecker checker = poiIds -> Set.of(101L);

        Map<String, Object> update = newNode(fake, checker)
                .apply(new OverAllState(state(background(SAT, SAT, "5000"), timeline, candidates, guide(), 0)));
        print("实体存在性：102 不在库或状态非正常", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertFalse(result.isHardChecksPassed());
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE), "实体问题无节点可修 → END");
        assertTrue(result.isBestEffort());
        EvalIssue entityIssue = result.getUnresolvedIssues().stream()
                .filter(i -> i.getType() == com.tripmap.graph.eval.EvalIssueType.ENTITY_EXISTENCE)
                .findFirst().orElseThrow();
        assertEquals(List.of(102L), entityIssue.getRelatedPoiIds());
        assertEquals(0, fake.totalCalls.get());
    }

    // ===================== 用例：软评分路径 =====================

    @Test
    void 五项全过_软评分高分_评测通过与END() {
        System.out.println("""

                ========== 场景：3.11.2 五项硬校验全过 + 软评分 4/4/5 ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"preferenceMatch":{"score":4,"comment":"选点契合文化深度偏好"},
                 "pace":{"score":4,"comment":"节奏适中，收尾不晚"},
                 "guideReadability":{"score":5,"comment":"结构清晰、叙述连贯"},
                 "issues":[]}""");
        List<PoiCandidate> candidates = List.of(
                poi(101, "西溪湿地", null, "50"),
                poi(102, "灵隐寺", null, "30"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(11, 30), 150, 0),
                stop(2, 102, "灵隐寺", LocalTime.of(11, 50), LocalTime.of(13, 30), 100, 20)), List.of()));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SAT, "5000"), timeline, candidates, guide(), 0)));
        print("软评分：偏好 4 / 节奏 4 / 可读性 5 → 总分 4.33", update, fake.totalCalls.get());
        System.out.println("  ---- 软评分 prompt 关键素材 ----");
        fake.userMessages.get(0).lines()
                .filter(l -> l.contains("西溪湿地") || l.contains("偏好"))
                .limit(4)
                .forEach(l -> System.out.println("    " + l));

        EvalResult result = eval(update);
        assertTrue(result.isHardChecksPassed());
        assertTrue(result.isPassed());
        assertEquals(0, new BigDecimal("4.33").compareTo(result.getSoftScore()));
        assertEquals(3, result.getSoftScores().size());
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertEquals(0, update.get(StateKeys.RETRY_COUNT));
        assertEquals(1, fake.totalCalls.get(), "只调一次软评分，不重跑任何规划节点");
        assertTrue(fake.userMessages.get(0).contains("西溪湿地"), "软评分材料应含已定时间线");
    }

    @Test
    void 软评分不达标_按最低维度回时间线() {
        System.out.println("""

                ========== 场景：3.11.2/3.11.4 软评分总分 2.67 < 达标线 3.0（最低维度：节奏 2 分） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"preferenceMatch":{"score":4,"comment":"偏好匹配良好"},
                 "pace":{"score":2,"comment":"第 1 天 20:40 才结束，收尾过晚"},
                 "guideReadability":{"score":2,"comment":"叙述偏流水账"},
                 "issues":[]}""");
        List<PoiCandidate> candidates = List.of(poi(101, "西溪湿地", null, "50"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(11, 30), 150, 0)), List.of()));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SAT, "5000"), timeline, candidates, guide(), 0)));
        print("软评分不达标：4/2/2 → 总分 2.67，最低维度节奏 2 分", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertTrue(result.isHardChecksPassed());
        assertFalse(result.isPassed());
        assertEquals(0, new BigDecimal("2.67").compareTo(result.getSoftScore()));
        assertEquals("timeline", update.get(StateKeys.NEXT_NODE), "节奏问题 → 时间线节点");
        FixHint hint = fixHint(update);
        assertEquals(FixHint.TYPE_PACE, hint.getType());
        assertTrue(hint.getHint().contains("低于达标线"));
        assertEquals(1, update.get(StateKeys.RETRY_COUNT));
    }

    @Test
    void 软评分列出问题_按问题类别路由() {
        System.out.println("""

                ========== 场景：3.11.2/3.11.3 软评分列出 PREFERENCE 问题 → 回候选筛选 ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"preferenceMatch":{"score":3,"comment":"偏好覆盖一般"},
                 "pace":{"score":4,"comment":"节奏合理"},
                 "guideReadability":{"score":4,"comment":"表达清楚"},
                 "issues":[{"category":"PREFERENCE","detail":"用户偏好文化深度，但当天以自然景观为主，建议换入一处文博展馆"}]}""");
        List<PoiCandidate> candidates = List.of(poi(101, "西溪湿地", null, "50"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(11, 30), 150, 0)), List.of()));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SAT, "5000"), timeline, candidates, guide(), 0)));
        print("软评分问题：PREFERENCE（偏好不匹配）", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertFalse(result.isPassed());
        assertEquals("filter_candidates", update.get(StateKeys.NEXT_NODE), "偏好问题 → 候选筛选");
        assertEquals(FixHint.TYPE_PREFERENCE, fixHint(update).getType());
        assertEquals(1, result.getIssues().size());
        assertFalse(result.getIssues().get(0).isHard(), "软评分问题标记为 hard=false");
    }

    @Test
    void 重试超限_输出当前最优与未解决问题() {
        System.out.println("""

                ========== 场景：3.11.4 重试已达上限 3 次，预算仍超支 → 不再回退 ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("重试超限不应再调用 LLM（硬校验未过短路）");
        });
        List<PoiCandidate> candidates = List.of(
                poi(101, "西溪湿地", null, "150"),
                poi(102, "灵隐寺", null, "150"));
        ItineraryTimeline timeline = timeline(day(1, SAT, List.of(
                stop(1, 101, "西溪湿地", LocalTime.of(9, 0), LocalTime.of(11, 30), 150, 0),
                stop(2, 102, "灵隐寺", LocalTime.of(11, 50), LocalTime.of(13, 30), 100, 20)), List.of()));

        Map<String, Object> update = newNode(fake, PoiExistenceChecker.passAll())
                .apply(new OverAllState(state(background(SAT, SAT, "300"), timeline, candidates, guide(), 3)));
        print("重试 3/3 已耗尽，预算 500 > 300 仍未修复", update, fake.totalCalls.get());

        EvalResult result = eval(update);
        assertFalse(result.isPassed());
        assertTrue(result.isBestEffort(), "超限输出当前最优 + 未解决问题提示");
        assertEquals(StateGraph.END, update.get(StateKeys.NEXT_NODE));
        assertEquals(3, update.get(StateKeys.RETRY_COUNT), "超限后不再累加重试次数");
        assertEquals(List.of("BUDGET"),
                result.getUnresolvedIssues().stream().map(i -> i.getType().name()).toList());
        assertNull(fixHint(update).getType());
        assertEquals(0, fake.totalCalls.get());
    }
}
