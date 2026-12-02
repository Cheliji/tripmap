package com.tripmap.graph.node.timeline;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.node.arrange.ClusterDayArranger;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.DateMapping;
import com.tripmap.graph.state.DayArrangeResult;
import com.tripmap.graph.state.ItineraryTimeline;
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
import com.tripmap.tool.weather.dto.WeatherQueryOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 时间线组装节点单测（任务 3.9.1 / 3.9.2）。
 *
 * <p>通勤矩阵与天气工具走 Mockito 桩（矩阵统一 20 分钟/段）；局部重问走真实
 * {@link ClusterDayArranger} + FakeChatClient（按提问次数分派响应）。装配口径
 * 固定为 {@link TimelineConfig#mvpDefault()}：09:00 出发 / 21:00 收尾 / ×1.2 buffer /
 * 17:30 日落近似 / 午餐 11:30~14:00。按 AGENTS.md 定规输出人读日志。</p>
 */
class TimelineNodeTest {

    /** 行程窗口：2026-12-05（周六）~ 2026-12-06（周日） */
    private static final LocalDate SAT = LocalDate.parse("2026-12-05");
    private static final LocalDate SUN = LocalDate.parse("2026-12-06");

    /** Fake LLM：局部重问响应脚本（按提问次数分派） */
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
                    m[i][j] = i == j ? 0 : 1200L;   // 段间通勤统一 20 分钟
                }
            }
            return CommuteMatrixOutput.builder()
                    .poiIds(ids).durationsSeconds(m).missingPairs(List.of())
                    .mode(in.getMode()).apiCallCount(0).cacheHitCount(n * (n - 1) / 2).degraded(false)
                    .build();
        });
        weatherTool = mock(WeatherQueryTool.class);
        when(weatherTool.execute(any())).thenAnswer(inv -> {
            List<DailyWeather> daily = new ArrayList<>();
            daily.add(DailyWeather.builder().date(SAT.toString())
                    .dayCondition("晴").nightCondition("晴")
                    .tempMaxC(12.0).tempMinC(5.0).precipProbabilityPct(10.0).build());
            daily.add(DailyWeather.builder().date(SUN.toString())
                    .dayCondition("多云").nightCondition("晴")
                    .tempMaxC(11.0).tempMinC(4.0).precipProbabilityPct(20.0).build());
            return WeatherQueryOutput.builder().city("杭州").daily(daily)
                    .degraded(false).attribution("和风天气 QWeather").build();
        });
    }

    private TimelineNode newNode(FakeChatClient fake) {
        ClusterDayArranger arranger = new ClusterDayArranger(new StructuredChatClient(fake),
                new PromptStore(), commuteTool, weatherTool, CommuteMode.BUS);
        return new TimelineNode(arranger, commuteTool, TimelineConfig.mvpDefault());
    }

    // ===================== 测试数据构造 =====================

    private static String span(String open, String close) {
        return "[{\"open\":\"" + open + "\",\"close\":\"" + close + "\"}]";
    }

    /** 仅周六/周日有效的 open_hours（其余天 null=未知） */
    private static String openHours(String sat, String sun) {
        return "{\"mon\":null,\"tue\":null,\"wed\":null,\"thu\":null,\"fri\":null,"
                + "\"sat\":" + sat + ",\"sun\":" + sun + "}";
    }

    private PoiCandidate poi(long id, String name, String district, String category,
                             Integer duration, String tags, String openHours) {
        return PoiCandidate.builder()
                .id(id).name(name).district(district).category(category)
                .tags(tags == null ? List.of() : List.of(tags.split("、")))
                .rating(new BigDecimal("4.5"))
                .suggestDuration(duration)
                .openHours(openHours)
                .build();
    }

    private DayArrangeResult arrange(int seq, Long... orderedIds) {
        return DayArrangeResult.builder()
                .clusterSeq(seq)
                .orderedPoiIds(List.of(orderedIds))
                .candidateDates(List.of())
                .build();
    }

    private Map<String, Object> state(List<DayCluster> clusters,
                                      List<DayArrangeResult> arranges,
                                      Map<Integer, LocalDate> mapping) {
        BackgroundSchema background = BackgroundSchema.builder()
                .adults(2).city("杭州").startDate(SAT).endDate(SUN)
                .budget(new BigDecimal("5000")).build();
        Map<String, Object> state = new LinkedHashMap<>();
        state.put(StateKeys.BACKGROUND, background);
        state.put(StateKeys.CLUSTERS, ClusterOutput.builder()
                .clusters(clusters).days(clusters.size()).anchorGroupCount(0).build());
        state.put(StateKeys.DAY_ARRANGE, arranges);
        state.put(StateKeys.DATE_MAPPING, DateMapping.builder().clusterToDate(mapping).build());
        return state;
    }

    @SuppressWarnings("unchecked")
    private ItineraryTimeline timeline(Map<String, Object> update) {
        return (ItineraryTimeline) update.get(StateKeys.TIMELINE);
    }

    private static void printDay(ItineraryTimeline.DayTimeline day) {
        System.out.printf("  第%d天 %s 区域=%s 通勤合计=%d分 替补=%s%n",
                day.getDaySeq(), day.getDate(), day.getAreaSummary(),
                day.getTotalCommuteMinutes(), day.getSubstitutePoiIds());
        System.out.printf("    %-4s %-10s %-8s %-8s %-8s %-8s %-8s%n",
                "seq", "景点", "到达", "离开", "游玩(分)", "通勤(分)", "等待(分)");
        for (ItineraryTimeline.Stop s : day.getStops()) {
            System.out.printf("    %-4d %-10s %-8s %-8s %-8d %-8s %-8d%n",
                    s.getSeq(), s.getPoiName(), s.getArriveTime(), s.getDepartTime(),
                    s.getPlayDurationMinutes(),
                    s.getCommutePrevMinutes() == null ? "缺失" : s.getCommutePrevMinutes(),
                    s.getWaitMinutes());
        }
        day.getViolations().forEach(v -> System.out.println("    提示：" + v));
    }

    // ===================== 用例 =====================

    @Test
    void 两日装配_happyPath_等开门等日落与分类默认时长() {
        System.out.println("""

                ========== 场景：3.9.1 happy path —— 两日装配（等开门/等日落/分类默认时长） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("happy path 不应触发局部重问");
        });
        // 簇1（周六）：101 灵隐寺 100分→120分 buffer；102 武林广场 时长缺失→城市广场默认 60→72 分
        DayCluster c1 = DayCluster.builder().clusterSeq(1).points(List.of(
                poi(101, "灵隐寺", "西湖区", "人文古迹", 100, "文化深度",
                        openHours(span("08:00", "17:00"), span("08:00", "17:00"))),
                poi(102, "武林广场", "西湖区", "城市广场", null, null, null))).build();
        // 簇2（周日）：201 博物馆 240→288 分；202 河坊街（夜景）17:00 开门→等开门+等日落
        DayCluster c2 = DayCluster.builder().clusterSeq(2).points(List.of(
                poi(201, "西湖博物馆", "上城区", "文博展馆", 240, "室内",
                        openHours(span("09:00", "17:00"), span("09:00", "17:00"))),
                poi(202, "河坊街", "上城区", "商圈街区", 90, "夜景、美食聚集",
                        openHours(span("17:00", "22:00"), span("17:00", "22:00"))))).build();
        // 故意乱序给映射（簇2 在前），验证按日期升序装配
        Map<Integer, LocalDate> mapping = new LinkedHashMap<>();
        mapping.put(2, SUN);
        mapping.put(1, SAT);

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state(
                List.of(c1, c2),
                List.of(arrange(1, 101L, 102L), arrange(2, 201L, 202L)),
                mapping)));

        ItineraryTimeline timeline = timeline(update);
        timeline.getDays().forEach(TimelineNodeTest::printDay);
        System.out.printf("  next_node=%s，LLM 调用=%d 次%n",
                update.get(StateKeys.NEXT_NODE), fake.totalCalls.get());

        assertEquals(TimelineNode.NEXT_GUIDE, update.get(StateKeys.NEXT_NODE));
        assertEquals(2, timeline.getDays().size());
        // 按日期升序，daySeq = 出行第 N 天
        assertEquals(SAT, timeline.getDays().get(0).getDate());
        assertEquals(1, timeline.getDays().get(0).getDaySeq());
        ItineraryTimeline.DayTimeline day1 = timeline.getDays().get(0);
        // 101：09:00 到（在 08:00 开门后，无等待），游玩 100×1.2=120 → 11:00 离开
        assertEquals(LocalTime.of(9, 0), day1.getStops().get(0).getArriveTime());
        assertEquals(LocalTime.of(11, 0), day1.getStops().get(0).getDepartTime());
        assertEquals(0, day1.getStops().get(0).getWaitMinutes());
        // 102：通勤 20 分 → 11:20 到；时长缺失按城市广场默认 60×1.2=72 → 12:32 离开
        assertEquals(LocalTime.of(11, 20), day1.getStops().get(1).getArriveTime());
        assertEquals(72, day1.getStops().get(1).getPlayDurationMinutes());
        assertEquals(LocalTime.of(12, 32), day1.getStops().get(1).getDepartTime());
        assertEquals(20, day1.getTotalCommuteMinutes());
        assertEquals("西湖区", day1.getAreaSummary());
        assertTrue(day1.getSubstitutePoiIds().isEmpty());
        // 202：14:08 到，等开门至 17:00 + 等日落至 17:30（等待 202 分），游玩 90×1.2=108 → 19:18
        ItineraryTimeline.DayTimeline day2 = timeline.getDays().get(1);
        ItineraryTimeline.Stop night = day2.getStops().get(1);
        assertEquals(LocalTime.of(14, 8), night.getArriveTime());
        assertEquals(202, night.getWaitMinutes());
        assertEquals(LocalTime.of(19, 18), night.getDepartTime());
        assertEquals("上城区", day2.getAreaSummary());
        // happy path：零 LLM 重问、零天气查询（懒加载未触发）
        assertEquals(0, fake.totalCalls.get());
        verify(weatherTool, times(0)).execute(any());
    }

    @Test
    void 当日闭馆_移除并记提示_不作替补不触发重问() {
        System.out.println("""

                ========== 场景：3.9.1/3.9.2 —— 当日确定闭馆：移除 + 提示（闭馆日不作替补） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> {
            throw new IllegalStateException("闭馆降级不应触发局部重问");
        });
        DayCluster c1 = DayCluster.builder().clusterSeq(1).points(List.of(
                poi(301, "浙江美术馆", "西湖区", "文博展馆", 120, "室内",
                        openHours(span("09:00", "17:00"), "[]")),   // 周日闭馆
                poi(302, "长桥公园", "西湖区", "公园乐园", 120, null,
                        openHours(span("09:00", "17:00"), span("09:00", "17:00"))))).build();

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state(
                List.of(c1), List.of(arrange(1, 301L, 302L)), Map.of(1, SUN))));

        ItineraryTimeline.DayTimeline day = timeline(update).getDays().get(0);
        printDay(day);

        assertEquals(1, day.getStops().size());
        assertEquals(302L, day.getStops().get(0).getPoiId());
        assertEquals(0, day.getStops().get(0).getCommutePrevMinutes(), "前站被移除后成为首站，通勤记 0");
        assertTrue(day.getSubstitutePoiIds().isEmpty(), "闭馆点不作替补");
        assertTrue(day.getViolations().stream().anyMatch(v -> v.contains("闭馆")), "应记录闭馆移除提示");
        assertEquals(0, fake.totalCalls.get());
    }

    @Test
    void 错过开放时段_局部重问该簇_新顺序修复并回写() {
        System.out.println("""

                ========== 场景：3.9.1 局部重问 —— 到达错过开放时段，重问后新顺序修复 ==========""");
        // 初始顺序 [302,301]：302 等到 13:00 开门，301 到达 15:44 已错过 11:00 关门
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"orderedPoiIds":[301,302],"candidateDates":[
                  {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        DayCluster c1 = DayCluster.builder().clusterSeq(1).points(List.of(
                poi(301, "胡雪岩故居", "上城区", "人文古迹", 60, null,
                        openHours(span("09:00", "11:00"), span("09:00", "11:00"))),
                poi(302, "城隍阁", "上城区", "人文古迹", 120, null,
                        openHours(span("13:00", "17:00"), span("13:00", "17:00"))))).build();

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state(
                List.of(c1), List.of(arrange(1, 302L, 301L)), Map.of(1, SAT))));

        ItineraryTimeline.DayTimeline day = timeline(update).getDays().get(0);
        printDay(day);
        System.out.printf("  LLM 重问次数=%d%n", fake.totalCalls.get());
        System.out.println("  ---- 重问 prompt 关键行 ----");
        fake.userMessages.get(0).lines()
                .filter(l -> l.contains("已确定") || l.contains("错过"))
                .forEach(l -> System.out.println("    " + l));

        assertEquals(1, fake.totalCalls.get(), "局部重问一次即修复");
        assertTrue(fake.userMessages.get(0).contains("已确定为 2026-12-05"), "重问应告知日期已定稿");
        assertTrue(fake.userMessages.get(0).contains("错过当日全部开放时段"), "重问应携带违例原因");
        assertEquals(List.of(301L, 302L), day.getStops().stream().map(ItineraryTimeline.Stop::getPoiId).toList());
        // 301：09:00~10:12；302：10:32 到等开门至 13:00（等 148 分），15:24 离开
        assertEquals(LocalTime.of(10, 12), day.getStops().get(0).getDepartTime());
        assertEquals(148, day.getStops().get(1).getWaitMinutes());
        assertEquals(LocalTime.of(15, 24), day.getStops().get(1).getDepartTime());
        // 局部重问后的新顺序回写 day_arrange，保持 State 一致
        @SuppressWarnings("unchecked")
        List<DayArrangeResult> writtenBack = (List<DayArrangeResult>) update.get(StateKeys.DAY_ARRANGE);
        assertEquals(List.of(301L, 302L), writtenBack.get(0).getOrderedPoiIds());
    }

    @Test
    void 重问耗尽_不可修复站降级为当日替补() {
        System.out.println("""

                ========== 场景：3.9.1/3.9.2 最终装配 —— 重问耗尽，错过时段的站降级为替补 ==========""");
        // LLM 坚持坏顺序 [302,301]：重问后仍违例 → 最终装配把 301 移入替补
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"orderedPoiIds":[302,301],"candidateDates":[
                  {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        DayCluster c1 = DayCluster.builder().clusterSeq(1).points(List.of(
                poi(301, "胡雪岩故居", "上城区", "人文古迹", 60, null,
                        openHours(span("09:00", "11:00"), span("09:00", "11:00"))),
                poi(302, "城隍阁", "上城区", "人文古迹", 120, null,
                        openHours(span("13:00", "17:00"), span("13:00", "17:00"))))).build();

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state(
                List.of(c1), List.of(arrange(1, 302L, 301L)), Map.of(1, SAT))));

        ItineraryTimeline.DayTimeline day = timeline(update).getDays().get(0);
        printDay(day);

        assertEquals(1, fake.totalCalls.get(), "重问上限 1 次");
        assertEquals(List.of(302L), day.getStops().stream().map(ItineraryTimeline.Stop::getPoiId).toList());
        assertEquals(List.of(301L), day.getSubstitutePoiIds(), "错过开放时段的站降级为当日替补");
        assertTrue(day.getViolations().stream().anyMatch(v -> v.contains("移入当日替补")), "降级原因应记录");
    }

    @Test
    void 收尾过晚_重问无效_循环裁尾入替补() {
        System.out.println("""

                ========== 场景：3.9.1/3.9.2 最终装配 —— 收尾过晚循环裁尾（3×360 分装不下） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"orderedPoiIds":[401,402,403],"candidateDates":[
                  {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        DayCluster c1 = DayCluster.builder().clusterSeq(1).points(List.of(
                poi(401, "西溪湿地", "西湖区", "名胜自然", 300, null, null),
                poi(402, "植物园", "西湖区", "公园乐园", 300, null, null),
                poi(403, "曲院风荷", "西湖区", "公园乐园", 300, null, null))).build();

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state(
                List.of(c1), List.of(arrange(1, 401L, 402L, 403L)), Map.of(1, SAT))));

        ItineraryTimeline.DayTimeline day = timeline(update).getDays().get(0);
        printDay(day);

        // 401 09:00~15:00；402 15:20~21:20 已超 21:00 收尾 → 裁 403、再裁 402
        assertEquals(List.of(401L), day.getStops().stream().map(ItineraryTimeline.Stop::getPoiId).toList());
        assertEquals(List.of(403L, 402L), day.getSubstitutePoiIds(), "按裁尾顺序入替补");
        assertTrue(day.getViolations().stream().anyMatch(v -> v.contains("收尾将超过建议时间")));
        assertTrue(day.getStops().get(0).getDepartTime().isBefore(LocalTime.of(21, 0)));
    }

    @Test
    void 夜景排太早_局部重问后移_日落后开始() {
        System.out.println("""

                ========== 场景：3.9.2 夜景装配校验 —— 夜景排首位过早，重问后移至日落之后 ==========""");
        // 初始 [502夜景, 501]：夜景 09:00 开始等日落 510 分 > 上限 → 重问；新顺序 [501,502] 修复
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"orderedPoiIds":[501,502],"candidateDates":[
                  {"date":"2026-12-05","score":5,"reason":"a"},{"date":"2026-12-06","score":3,"reason":"b"}]}""");
        DayCluster c1 = DayCluster.builder().clusterSeq(1).points(List.of(
                poi(501, "浙江省博物馆", "西湖区", "文博展馆", 420, "室内", null),
                poi(502, "西湖天地", "西湖区", "商圈街区", 60, "夜景", null))).build();

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state(
                List.of(c1), List.of(arrange(1, 502L, 501L)), Map.of(1, SAT))));

        ItineraryTimeline.DayTimeline day = timeline(update).getDays().get(0);
        printDay(day);
        System.out.printf("  LLM 重问次数=%d%n", fake.totalCalls.get());

        assertEquals(1, fake.totalCalls.get());
        assertTrue(fake.userMessages.get(0).contains("早于日落时段"), "重问应携带夜景违例原因");
        assertEquals(List.of(501L, 502L), day.getStops().stream().map(ItineraryTimeline.Stop::getPoiId).toList());
        // 501 09:00 起 420×1.2=504 分 → 17:24；502 通勤 20 分 → 17:44 到，已近日落无需等待
        ItineraryTimeline.Stop night = day.getStops().get(1);
        assertEquals(LocalTime.of(17, 44), night.getArriveTime());
        assertEquals(0, night.getWaitMinutes());
        assertTrue(day.getViolations().isEmpty(), "修复后无残留提示");
    }
}
