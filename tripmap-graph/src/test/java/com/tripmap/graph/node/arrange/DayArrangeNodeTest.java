package com.tripmap.graph.node.arrange;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.DayArrangeResult;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.DayCluster;
import com.tripmap.tool.commute.CommuteMode;
import com.tripmap.tool.commute.CommuteMatrixTool;
import com.tripmap.tool.commute.dto.CommuteMatrixInput;
import com.tripmap.tool.commute.dto.CommuteMatrixOutput;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.weather.WeatherQueryTool;
import com.tripmap.tool.weather.dto.DailyWeather;
import com.tripmap.tool.weather.dto.WeatherQueryInput;
import com.tripmap.tool.weather.dto.WeatherQueryOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 日内编排节点单测（任务 3.7.1 / 3.7.2）。
 *
 * <p>通勤矩阵与天气工具走 Mockito 桩；LLM 走 FakeChatClient（按用户消息内容分派响应，
 * 支持按调用次序编排"先错后对"的重试脚本）。按 AGENTS.md 定规输出人读日志。</p>
 */
class DayArrangeNodeTest {

    /** 行程窗口：2026-12-05（周六）~ 2026-12-06（周日） */
    private static final LocalDate START = LocalDate.parse("2026-12-05");
    private static final LocalDate END = LocalDate.parse("2026-12-06");

    /** 101 号景点：周日闭馆样例（周六开放 09:00-17:00） */
    private static final String SUNDAY_CLOSED = """
            {"mon":[{"open":"09:00","close":"17:00"}],"tue":[{"open":"09:00","close":"17:00"}],
            "wed":[{"open":"09:00","close":"17:00"}],"thu":[{"open":"09:00","close":"17:00"}],
            "fri":[{"open":"09:00","close":"17:00"}],"sat":[{"open":"09:00","close":"17:00"}],"sun":[]}""";

    /** Fake LLM：按首个 user 消息内容 + 该消息已被问次数分派响应；记录全部首次提问供断言 */
    static class FakeChatClient implements ChatClient {
        private final BiFunction<String, Integer, String> responder;
        private final Map<String, AtomicInteger> attempts = new java.util.concurrent.ConcurrentHashMap<>();
        final List<String> firstUserMessages = Collections.synchronizedList(new ArrayList<>());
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
            // 节点级重问会在原文后追加【修正要求】，归一化回原始提问再计数
            String key = first.split("\n\n【修正要求】", 2)[0];
            firstUserMessages.add(first);
            int attempt = attempts.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
            return new ChatResponse(responder.apply(key, attempt), "fake", "fake-model");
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

    private CommuteMatrixTool commuteTool;
    private WeatherQueryTool weatherTool;

    @BeforeEach
    void setUp() {
        commuteTool = mock(CommuteMatrixTool.class);
        when(commuteTool.execute(any())).thenAnswer(inv -> {
            CommuteMatrixInput in = inv.getArgument(0);
            List<Long> ids = in.getPoiIds();
            int n = ids.size();
            long[][] m = new long[n][n];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    m[i][j] = i == j ? 0 : (i + j + 1) * 300L;   // 5~10 分钟级样例
                }
            }
            return CommuteMatrixOutput.builder()
                    .poiIds(ids).durationsSeconds(m).missingPairs(List.of())
                    .mode(in.getMode()).apiCallCount(n * (n - 1) / 2).cacheHitCount(0).degraded(false)
                    .build();
        });
        weatherTool = mock(WeatherQueryTool.class);
        when(weatherTool.execute(any())).thenAnswer(inv -> {
            WeatherQueryInput in = inv.getArgument(0);
            List<DailyWeather> daily = new ArrayList<>();
            for (int i = 0; i < in.getDays(); i++) {
                LocalDate d = in.getStartDate().plusDays(i);
                if (d.equals(END)) {
                    // 12-06 超出预报窗口：降级日（无预报）
                    daily.add(DailyWeather.builder().date(d.toString()).degraded(true).build());
                } else {
                    daily.add(DailyWeather.builder().date(d.toString())
                            .dayCondition("多云").nightCondition("晴")
                            .tempMaxC(12.0).tempMinC(5.0).precipProbabilityPct(20.0)
                            .build());
                }
            }
            return WeatherQueryOutput.builder().city(in.getCity()).daily(daily)
                    .degraded(true).attribution("和风天气 QWeather").build();
        });
    }

    private DayArrangeNode newNode(FakeChatClient fake) {
        return new DayArrangeNode(new ClusterDayArranger(new StructuredChatClient(fake), new PromptStore(),
                commuteTool, weatherTool, CommuteMode.BUS));
    }

    private BackgroundSchema background() {
        return BackgroundSchema.builder()
                .adults(2).children(1)
                .city("杭州").startDate(START).endDate(END)
                .budget(new BigDecimal("5000"))
                .preferences(List.of("喜欢历史文化"))
                .build();
    }

    private PoiCandidate poi(long id, String name, String tags, String openHours) {
        return PoiCandidate.builder()
                .id(id).name(name).category("人文古迹")
                .tags(tags == null ? List.of() : List.of(tags.split("、")))
                .rating(new BigDecimal("4.6"))
                .ticketPrice(BigDecimal.ZERO)
                .suggestDuration(120)
                .openHours(openHours)
                .build();
    }

    private ClusterOutput clusters(List<DayCluster> list) {
        return ClusterOutput.builder().clusters(list).days(list.size()).anchorGroupCount(0).build();
    }

    private Map<String, Object> run(DayArrangeNode node, ClusterOutput clusterOutput) {
        return node.apply(new OverAllState(Map.of(
                StateKeys.BACKGROUND, background(),
                StateKeys.CLUSTERS, clusterOutput)));
    }

    @SuppressWarnings("unchecked")
    private List<DayArrangeResult> results(Map<String, Object> update) {
        return (List<DayArrangeResult>) update.get(StateKeys.DAY_ARRANGE);
    }

    @Test
    void 两簇并发编排_单点簇跳过通勤矩阵_无预报与闭馆注入prompt() {
        System.out.println("""
                
                ========== 场景：3.7.1 happy path —— 两簇并发（3 点簇 + 单点簇） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> msg.contains("[101]")
                ? """
                  {"orderedPoiIds":[103,101,102],"candidateDates":[
                    {"date":"2026-12-05","score":5,"reason":"周六晴好适合户外"},
                    {"date":"2026-12-06","score":3,"reason":"无预报按中性处理"}]}"""
                : """
                  {"orderedPoiIds":[201],"candidateDates":[
                    {"date":"2026-12-05","score":3,"reason":"中性"},
                    {"date":"2026-12-06","score":4,"reason":"室内为主不受天气影响"}]}""");
        ClusterOutput clusterOutput = clusters(List.of(
                DayCluster.builder().clusterSeq(1).anchored(false).points(List.of(
                        poi(101, "灵隐寺", "文化深度", SUNDAY_CLOSED),
                        poi(102, "飞来峰", "自然风光", null),
                        poi(103, "法喜寺", "文化深度", null))).build(),
                DayCluster.builder().clusterSeq(2).anchored(false).points(List.of(
                        poi(201, "浙江博物馆", "文化深度", null))).build()));

        Map<String, Object> update = run(newNode(fake), clusterOutput);

        List<DayArrangeResult> results = results(update);
        System.out.printf("  next_node = %s%n", update.get(StateKeys.NEXT_NODE));
        for (DayArrangeResult r : results) {
            System.out.printf("  簇%d 顺序=%s，日期评分=%s%n", r.getClusterSeq(), r.getOrderedPoiIds(),
                    r.getCandidateDates().stream()
                            .map(d -> d.getDate() + "=" + d.getScore() + "分(" + d.getReason() + ")").toList());
        }
        String cluster1Msg = fake.firstUserMessages.stream()
                .filter(m -> m.contains("[101]")).findFirst().orElseThrow();
        System.out.println("  ---- 簇1 prompt 关键素材核对 ----");
        System.out.println(cluster1Msg.lines()
                .filter(l -> l.contains("天气：") || l.contains("开放时段") || l.contains("通勤矩阵")
                        || l.trim().matches("^\\d+.*"))
                .map(l -> "    " + l).reduce("", (a, b) -> a + "\n" + b));

        assertEquals(DayArrangeNode.NEXT_DATE_ARRANGE, update.get(StateKeys.NEXT_NODE));
        assertEquals(2, results.size());
        assertEquals(1, results.get(0).getClusterSeq(), "结果按 clusterSeq 升序");
        assertEquals(List.of(103L, 101L, 102L), results.get(0).getOrderedPoiIds());
        assertEquals(LocalDate.parse("2026-12-05"), results.get(0).getCandidateDates().get(0).getDate());
        assertEquals(5, results.get(0).getCandidateDates().get(0).getScore());
        // 单点簇不调用通勤矩阵（工具契约 ≥2 点）：两簇只调一次
        verify(commuteTool, times(1)).execute(any());
        // prompt 素材：无预报显式标注、闭馆日注入、矩阵分钟数注入
        assertTrue(cluster1Msg.contains("无预报"), "降级天气日应标注无预报");
        assertTrue(cluster1Msg.contains("12-06(周日) 闭馆"), "101 周日闭馆应注入 prompt");
        assertTrue(cluster1Msg.contains("未知（按 24h 开放处理）"), "open_hours 缺失按 24h 口径说明");
        assertTrue(cluster1Msg.contains("公交"), "矩阵应标注出行方式");
    }

    @Test
    void 清单外ID_结构化封装拒绝重问_第二次合格() {
        System.out.println("""
                
                ========== 场景：3.7.2 清单外 poiId —— 拒绝重问（StructuredChatClient 内） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> attempt == 1
                ? """
                  {"orderedPoiIds":[101,999],"candidateDates":[
                    {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}"""
                : """
                  {"orderedPoiIds":[102,101],"candidateDates":[
                    {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        ClusterOutput clusterOutput = clusters(List.of(DayCluster.builder().clusterSeq(1)
                .points(List.of(poi(101, "灵隐寺", null, null), poi(102, "飞来峰", null, null))).build()));

        Map<String, Object> update = run(newNode(fake), clusterOutput);

        System.out.printf("  LLM 调用次数 = %d（预期 2：清单外 ID 拒绝后自我修正）%n", fake.totalCalls.get());
        System.out.printf("  最终顺序     = %s%n", results(update).get(0).getOrderedPoiIds());

        assertEquals(2, fake.totalCalls.get());
        assertEquals(List.of(102L, 101L), results(update).get(0).getOrderedPoiIds());
    }

    @Test
    void 遗漏簇内景点_节点级重问_反馈带遗漏明细() {
        System.out.println("""
                
                ========== 场景：3.7.2 全覆盖校验 —— 遗漏景点 ID，节点级重问 ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> attempt == 1
                ? """
                  {"orderedPoiIds":[101],"candidateDates":[
                    {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}"""
                : """
                  {"orderedPoiIds":[101,102],"candidateDates":[
                    {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        ClusterOutput clusterOutput = clusters(List.of(DayCluster.builder().clusterSeq(1)
                .points(List.of(poi(101, "灵隐寺", null, null), poi(102, "飞来峰", null, null))).build()));

        Map<String, Object> update = run(newNode(fake), clusterOutput);

        String reaskMsg = fake.firstUserMessages.get(1);
        System.out.printf("  LLM 调用次数 = %d（预期 2：节点级重问）%n", fake.totalCalls.get());
        System.out.printf("  重问反馈摘录 = %s%n", reaskMsg.lines()
                .filter(l -> l.contains("遗漏")).findFirst().orElse("(未找到)"));

        assertEquals(2, fake.totalCalls.get());
        assertTrue(reaskMsg.contains("【修正要求】"), "重问应携带修正要求");
        assertTrue(reaskMsg.contains("遗漏"), "反馈应指明遗漏的景点 ID");
        assertEquals(List.of(101L, 102L), results(update).get(0).getOrderedPoiIds());
    }

    @Test
    void 日期超出行程窗口_节点级重问_第二次修正() {
        System.out.println("""
                
                ========== 场景：3.7.2 日期窗口校验 —— 推荐日期超出窗口，节点级重问 ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> attempt == 1
                ? """
                  {"orderedPoiIds":[101],"candidateDates":[
                    {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-07","score":3,"reason":"超出窗口"}]}"""
                : """
                  {"orderedPoiIds":[101],"candidateDates":[
                    {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        ClusterOutput clusterOutput = clusters(List.of(DayCluster.builder().clusterSeq(1)
                .points(List.of(poi(101, "灵隐寺", null, null))).build()));

        Map<String, Object> update = run(newNode(fake), clusterOutput);

        String reaskMsg = fake.firstUserMessages.get(1);
        System.out.printf("  LLM 调用次数 = %d（预期 2）%n", fake.totalCalls.get());
        System.out.printf("  重问反馈摘录 = %s%n", reaskMsg.lines()
                .filter(l -> l.contains("超出") || l.contains("缺少")).map(l -> l.trim())
                .reduce("", (a, b) -> a + " | " + b));

        assertEquals(2, fake.totalCalls.get());
        assertTrue(reaskMsg.contains("超出行程窗口"), "反馈应指明日期超窗");
        assertEquals(LocalDate.parse("2026-12-06"),
                results(update).get(0).getCandidateDates().get(1).getDate());
    }

    @Test
    void 持续不合格_重问耗尽_抛外部服务异常不降级() {
        System.out.println("""
                
                ========== 场景：3.7.2 持续不合格 —— 重问耗尽抛 400004（降级兜底暂不做） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"orderedPoiIds":[101],"candidateDates":[
                  {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        ClusterOutput clusterOutput = clusters(List.of(DayCluster.builder().clusterSeq(1)
                .points(List.of(poi(101, "灵隐寺", null, null), poi(102, "飞来峰", null, null))).build()));

        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> run(newNode(fake), clusterOutput));

        System.out.printf("  LLM 调用次数 = %d（预期 %d：首次 + 重问 %d 次）%n",
                fake.totalCalls.get(), 1 + ClusterDayArranger.MAX_REASK, ClusterDayArranger.MAX_REASK);
        System.out.printf("  异常 code=%d，message=%s%n", e.getCode(), e.getMessage());

        assertEquals(1 + ClusterDayArranger.MAX_REASK, fake.totalCalls.get());
        assertEquals(400004, e.getCode());
        assertTrue(e.getMessage().contains("持续不合格"));
    }
}
