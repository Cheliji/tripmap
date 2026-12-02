package com.tripmap.graph.node.guide;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.search.WebSearchTool;
import com.tripmap.tool.search.dto.SearchSourceItem;
import com.tripmap.tool.search.dto.WebSearchInput;
import com.tripmap.tool.search.dto.WebSearchOutput;
import com.tripmap.tool.weather.WeatherQueryTool;
import com.tripmap.tool.weather.dto.DailyWeather;
import com.tripmap.tool.weather.dto.WeatherQueryInput;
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
import java.util.function.Consumer;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 攻略生成节点单测（任务 3.10.1~3.10.4）。
 *
 * <p>联网搜索/天气走 Mockito 桩，LLM 走流式 FakeChatClient（按调用次数分派响应，
 * 按 24 字符切片推送增量）。覆盖：happy path（流式 + 分节装配 + 敏感事项核实提示）、
 * 景点顺序不一致重生成、重生成耗尽抛 400004、无来源事实句删除、联网素材为空降级、
 * 远期天气降级文案。按 AGENTS.md 定规输出人读日志。</p>
 */
class GuideNodeTest {

    private static final LocalDate SAT = LocalDate.parse("2026-12-05");
    private static final LocalDate SUN = LocalDate.parse("2026-12-06");

    /** 流式 Fake LLM：按第 N 次调用分派文本，按 24 字符切片模拟 token 流 */
    static class FakeChatClient implements ChatClient {
        private final IntFunction<String> responder;
        final List<String> userMessages = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger calls = new AtomicInteger();

        FakeChatClient(IntFunction<String> responder) {
            this.responder = responder;
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            throw new UnsupportedOperationException("攻略节点只走流式通道");
        }

        @Override
        public ChatResponse chatStream(ChatContext context, Consumer<String> onToken) {
            int attempt = calls.incrementAndGet();
            context.messages().stream()
                    .filter(m -> m.role() == ChatMessage.Role.USER)
                    .findFirst().ifPresent(m -> userMessages.add(m.content()));
            String text = responder.apply(attempt);
            for (int i = 0; i < text.length(); i += 24) {
                onToken.accept(text.substring(i, Math.min(text.length(), i + 24)));
            }
            return new ChatResponse(text, "fake", "fake-model");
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

    /** 收集型接收端：记录增量与重生成信号 */
    static class RecordingSink implements GuideTokenSink {
        final List<String> tokens = Collections.synchronizedList(new ArrayList<>());
        final List<String> restarts = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onToken(String delta) {
            tokens.add(delta);
        }

        @Override
        public void onRestart(String reason) {
            restarts.add(reason);
        }

        String text() {
            return String.join("", tokens);
        }
    }

    private WebSearchTool searchTool;
    private WeatherQueryTool weatherTool;

    @BeforeEach
    void setUp() {
        searchTool = mock(WebSearchTool.class);
        weatherTool = mock(WeatherQueryTool.class);
    }

    // ===================== 测试数据 =====================

    private BackgroundSchema background() {
        return BackgroundSchema.builder()
                .adults(2).children(0).elders(0)
                .city("杭州").startDate(SAT).endDate(SUN)
                .budget(new BigDecimal("5000"))
                .preferences(List.of("历史文化"))
                .build();
    }

    private ItineraryTimeline timeline() {
        ItineraryTimeline.DayTimeline day1 = ItineraryTimeline.DayTimeline.builder()
                .daySeq(1).date(SAT).areaSummary("西湖区").totalCommuteMinutes(20)
                .substitutePoiIds(List.of())
                .stops(List.of(
                        stop(1, 101L, "灵隐寺", LocalTime.of(9, 0), LocalTime.of(11, 0), 120),
                        stop(2, 102L, "飞来峰", LocalTime.of(11, 20), LocalTime.of(12, 50), 90)))
                .violations(List.of())
                .build();
        ItineraryTimeline.DayTimeline day2 = ItineraryTimeline.DayTimeline.builder()
                .daySeq(2).date(SUN).areaSummary("上城区").totalCommuteMinutes(0)
                .substitutePoiIds(List.of())
                .stops(List.of(
                        stop(1, 201L, "浙江省博物馆", LocalTime.of(9, 0), LocalTime.of(12, 0), 180)))
                .violations(List.of())
                .build();
        return ItineraryTimeline.builder().days(List.of(day1, day2)).build();
    }

    private ItineraryTimeline.Stop stop(int seq, long id, String name, LocalTime arrive, LocalTime depart, int play) {
        return ItineraryTimeline.Stop.builder()
                .seq(seq).poiId(id).poiName(name)
                .arriveTime(arrive).departTime(depart)
                .playDurationMinutes(play).commutePrevMinutes(seq == 1 ? 0 : 20).waitMinutes(0)
                .build();
    }

    private Map<String, Object> state() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put(StateKeys.BACKGROUND, background());
        state.put(StateKeys.TIMELINE, timeline());
        return state;
    }

    /** 联网搜索桩：概况/美食各返回 1 条带 URL 来源，注意事项查询返回空（验证部分为空不影响整体） */
    private void stubSearch(int resultsForOverview, int resultsForFood, int resultsForNotices) {
        when(searchTool.execute(any())).thenAnswer(inv -> {
            WebSearchInput input = inv.getArgument(0);
            String q = input.getQuery();
            int count = q.contains("城市概况") ? resultsForOverview
                    : q.contains("美食") ? resultsForFood
                    : q.contains("注意事项") ? resultsForNotices : 0;
            List<SearchSourceItem> items = new ArrayList<>();
            for (int i = 1; i <= count; i++) {
                items.add(SearchSourceItem.builder()
                        .index(i)
                        .title(q.contains("美食") ? "杭州美食推荐" : "杭州旅游概览")
                        .url("https://example.com/" + Math.abs(q.hashCode()) + "/" + i)
                        .summary("缘起于唐宋，湖山与人文并重")
                        .build());
            }
            return WebSearchOutput.builder().query(q).results(items).empty(items.isEmpty())
                    .attribution("DeepSeek 联网搜索").build();
        });
    }

    /** 天气桩：true = 覆盖两日；false = 只覆盖周六（周日远期降级） */
    private void stubWeather(boolean coverBoth) {
        when(weatherTool.execute(any())).thenAnswer(inv -> {
            WeatherQueryInput input = inv.getArgument(0);
            List<DailyWeather> daily = new ArrayList<>();
            daily.add(DailyWeather.builder().date(SAT.toString()).dayCondition("晴").nightCondition("晴")
                    .tempMinC(5.0).tempMaxC(12.0).precipProbabilityPct(10.0).build());
            if (coverBoth) {
                daily.add(DailyWeather.builder().date(SUN.toString()).dayCondition("多云").nightCondition("晴")
                        .tempMinC(4.0).tempMaxC(11.0).precipProbabilityPct(20.0).build());
            }
            return WeatherQueryOutput.builder().city("杭州").daily(daily)
                    .degraded(!coverBoth).attribution("和风天气 QWeather").build();
        });
    }

    private GuideNode newNode(FakeChatClient fake, GuideTokenSink sink) {
        GuideMaterialCollector collector = new GuideMaterialCollector(searchTool, weatherTool, GuideConfig.mvpDefault());
        return new GuideNode(fake, new PromptStore(), collector, GuideConfig.mvpDefault(), sink);
    }

    /** 合规攻略：三节齐全、逐日景点顺序与时间线一致、事实句均带合法引用 */
    private static String goodGuide() {
        return """
                ## 城市概览
                杭州以湖山风光与南宋遗韵闻名[1]，当地饮食偏清淡，片儿川与定胜糕是常见选择[2]。

                ## 行程安排

                ### 第 1 天（2026-12-05 周六）

                上午先游灵隐寺，寺院香火鼎盛、山林清幽[1]；随后步行前往飞来峰，石刻造像集中，适合体力尚可时慢慢看。

                ### 第 2 天（2026-12-06 周日）

                上午参观浙江省博物馆，馆藏以书画与地方史见长[2]，室内展线适合阴雨天。

                ## 注意事项

                灵隐寺香花券需另行购买[1]，热门时段可能限流，出行前请再次核实开放与预约要求。
                """;
    }

    @SuppressWarnings("unchecked")
    private GuideContent guide(Map<String, Object> update) {
        return (GuideContent) update.get(StateKeys.GUIDE);
    }

    private static void printGuide(GuideContent guide) {
        System.out.printf("  概览=%d字，逐日=%d天，注意事项=%d字，来源=%d条，降级=%s，删除=%d句%n",
                guide.getCityOverview().length(), guide.getDays().size(), guide.getNotices().length(),
                guide.getSources().size(), guide.isFactsDegraded(), guide.getRemovedSentences().size());
        guide.getDays().forEach(d -> System.out.printf("  %s：%d字%n", d.getTitle(), d.getText().length()));
        guide.getSources().forEach(s -> System.out.printf("  [%d] %s - %s%n", s.getIndex(), s.getTitle(), s.getUrl()));
    }

    // ===================== 用例 =====================

    @Test
    void 两日攻略_happyPath_流式推送与分节装配() {
        System.out.println("""

                ========== 场景：3.10.1~3.10.4 happy path —— 流式推送 + 三节装配 + 敏感事项核实 ==========""");
        stubSearch(1, 1, 0);
        stubWeather(true);
        FakeChatClient fake = new FakeChatClient(attempt -> goodGuide());
        RecordingSink sink = new RecordingSink();

        Map<String, Object> update = newNode(fake, sink).apply(new OverAllState(state()));
        GuideContent guide = guide(update);
        printGuide(guide);
        System.out.printf("  next_node=%s，LLM 调用=%d 次，流式增量=%d 段，重生成信号=%d 次%n",
                update.get(StateKeys.NEXT_NODE), fake.calls.get(), sink.tokens.size(), sink.restarts.size());

        assertEquals(GuideNode.NEXT_EVAL, update.get(StateKeys.NEXT_NODE));
        assertEquals(1, fake.calls.get(), "合规输出不应重生成");
        assertTrue(sink.tokens.size() > 3, "应按增量逐段推送（token stream）");
        assertEquals(goodGuide(), sink.text(), "增量拼接应等于最终全文");
        assertTrue(sink.restarts.isEmpty());

        assertEquals(2, guide.getSources().size(), "两个查询各 1 条来源，序号跨查询连续编号");
        assertEquals(1, guide.getSources().get(0).getIndex());
        assertEquals(2, guide.getSources().get(1).getIndex());
        assertTrue(guide.getText().startsWith("## 城市概览"), "全文由代码按三节重新拼装");
        assertTrue(guide.getText().contains("### 第 1 天（2026-12-05 周六）"));
        assertTrue(guide.getNotices().contains("再次核实"), "原文已含核实提示，不重复追加");
        assertFalse(guide.isFactsDegraded());

        String prompt = fake.userMessages.get(0);
        System.out.println("  ---- prompt 关键素材核对 ----");
        prompt.lines().filter(l -> l.contains("灵隐寺") || l.contains("[1]") || l.contains("逐日天气"))
                .limit(8).forEach(l -> System.out.println("    " + l));
        assertTrue(prompt.contains("灵隐寺（09:00~11:00"), "时间线应注入 prompt（顺序即游览顺序）");
        assertTrue(prompt.indexOf("灵隐寺") < prompt.indexOf("飞来峰"), "prompt 中景点顺序应与计划一致");
        assertTrue(prompt.contains("[1] 标题："), "联网素材应按 [n] 编号注入");
        assertTrue(prompt.contains("2026-12-05（周六）：晴"), "逐日天气应注入 prompt");
    }

    @Test
    void 景点顺序不一致_重生成一次后通过() {
        System.out.println("""

                ========== 场景：3.10.3 顺序校验 —— 第 1 次把飞来峰写在灵隐寺前，重生成修复 ==========""");
        stubSearch(1, 1, 0);
        stubWeather(true);
        String wrongOrder = goodGuide().replace(
                "上午先游灵隐寺，寺院香火鼎盛、山林清幽[1]；随后步行前往飞来峰，石刻造像集中，适合体力尚可时慢慢看。",
                "上午先登飞来峰看石刻，再返回灵隐寺礼佛[1]。");
        FakeChatClient fake = new FakeChatClient(attempt -> attempt == 1 ? wrongOrder : goodGuide());
        RecordingSink sink = new RecordingSink();

        Map<String, Object> update = newNode(fake, sink).apply(new OverAllState(state()));
        GuideContent guide = guide(update);
        printGuide(guide);
        System.out.printf("  LLM 调用=%d 次，重生成信号=%d 次，信号文案=%s%n",
                fake.calls.get(), sink.restarts.size(), sink.restarts);
        System.out.println("  ---- 修正要求关键行 ----");
        fake.userMessages.get(1).lines().filter(l -> l.contains("修正要求") || l.contains("顺序"))
                .forEach(l -> System.out.println("    " + l));

        assertEquals(2, fake.calls.get(), "顺序不一致应重生成一次");
        assertEquals(1, sink.restarts.size(), "重生成前应通知前端清屏");
        assertTrue(sink.restarts.get(0).contains("顺序"));
        assertTrue(fake.userMessages.get(1).contains("修正要求"), "重问应携带具体问题");
        assertTrue(fake.userMessages.get(1).contains("出现顺序与计划不一致"));
        assertEquals(GuideNode.NEXT_EVAL, update.get(StateKeys.NEXT_NODE));
        // 最终成品按时间线顺序（重生成后的合规文本）
        assertTrue(guide.getDays().get(0).getText().indexOf("灵隐寺") < guide.getDays().get(0).getText().indexOf("飞来峰"));
    }

    @Test
    void 顺序持续不一致_重生成耗尽抛400004() {
        System.out.println("""

                ========== 场景：3.10.3 重生成耗尽 —— 连续 3 次顺序不一致，抛 400004 不降级 ==========""");
        stubSearch(1, 1, 0);
        stubWeather(true);
        String wrongOrder = goodGuide().replace(
                "上午先游灵隐寺，寺院香火鼎盛、山林清幽[1]；随后步行前往飞来峰，石刻造像集中，适合体力尚可时慢慢看。",
                "上午先登飞来峰看石刻，再返回灵隐寺礼佛[1]。");
        FakeChatClient fake = new FakeChatClient(attempt -> wrongOrder);
        RecordingSink sink = new RecordingSink();

        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> newNode(fake, sink).apply(new OverAllState(state())));

        System.out.printf("  异常码=%s，retryable=%s，LLM 调用=%d 次，重生成信号=%d 次%n",
                e.getCode(), e.isRetryable(), fake.calls.get(), sink.restarts.size());
        assertEquals(400004, e.getCode());
        assertFalse(e.isRetryable());
        assertEquals(3, fake.calls.get(), "首次 + 2 次重生成 = 3 次");
        assertEquals(2, sink.restarts.size(), "最后一次失败后不再重生成，也不清屏");
    }

    @Test
    void 无来源事实句删除_带引用事实句保留() {
        System.out.println("""

                ========== 场景：3.10.2 无来源事实句删除 —— 无引用/越界引用删除，合法引用保留 ==========""");
        stubSearch(1, 1, 0);
        stubWeather(true);
        String guideWithUncitedFacts = goodGuide()
                .replace("杭州以湖山风光与南宋遗韵闻名[1]，当地饮食偏清淡，片儿川与定胜糕是常见选择[2]。",
                        "杭州以湖山风光与南宋遗韵闻名[1]。西湖游船大约 2 小时。灵隐寺门票 75 元[9]。当地饮食偏清淡。")
                .replace("灵隐寺香花券需另行购买[1]，热门时段可能限流，出行前请再次核实开放与预约要求。",
                        "灵隐寺香花券需另行购买[1]。旺季单日接待量约 3 万人次。请提前规划游览路线。");
        FakeChatClient fake = new FakeChatClient(attempt -> guideWithUncitedFacts);
        RecordingSink sink = new RecordingSink();

        Map<String, Object> update = newNode(fake, sink).apply(new OverAllState(state()));
        GuideContent guide = guide(update);
        printGuide(guide);
        System.out.println("  ---- 删除明细 ----");
        guide.getRemovedSentences().forEach(r -> System.out.println("    - " + r));

        assertEquals(1, fake.calls.get(), "删除后顺序仍合规，不触发重生成");
        assertEquals(3, guide.getRemovedSentences().size(),
                "无引用事实句 2 句 + 越界引用 1 句被删除");
        assertTrue(guide.getRemovedSentences().stream().anyMatch(r -> r.contains("西湖游船大约 2 小时")));
        assertTrue(guide.getRemovedSentences().stream().anyMatch(r -> r.contains("引用序号越界")));
        assertFalse(guide.getText().contains("西湖游船大约 2 小时"), "无来源事实句不得出现在成品中");
        assertFalse(guide.getText().contains("门票 75 元"), "越界引用的幻觉事实不得出现在成品中");
        assertTrue(guide.getText().contains("片儿川") || guide.getText().contains("当地饮食偏清淡"),
                "无事实关键词的叙述句保留");
        assertTrue(guide.getNotices().contains("需另行购买[1]"));
    }

    @Test
    void 联网素材为空_概览与注意事项降级为引导语不编造() {
        System.out.println("""

                ========== 场景：3.10.1/3.10.2 素材降级 —— 联网搜索全空，只写引导语 ==========""");
        stubSearch(0, 0, 0);
        stubWeather(true);
        FakeChatClient fake = new FakeChatClient(attempt -> """
                ## 城市概览
                （无素材）

                ## 行程安排

                ### 第 1 天（2026-12-05 周六）

                上午先游灵隐寺，随后步行前往飞来峰。

                ### 第 2 天（2026-12-06 周日）

                上午参观浙江省博物馆。

                ## 注意事项
                （无素材）
                """);
        RecordingSink sink = new RecordingSink();

        Map<String, Object> update = newNode(fake, sink).apply(new OverAllState(state()));
        GuideContent guide = guide(update);
        printGuide(guide);
        System.out.println("  概览=" + guide.getCityOverview());
        System.out.println("  注意事项=" + guide.getNotices().replace("\n", "⏎"));

        assertTrue(guide.isFactsDegraded(), "素材为空应标记降级");
        assertEquals(GuideConfig.mvpDefault().getOverviewFallback(), guide.getCityOverview());
        assertTrue(guide.getNotices().startsWith(GuideConfig.mvpDefault().getNoticesFallback()));
        assertTrue(guide.getSources().isEmpty());
        assertTrue(fake.userMessages.get(0).contains("禁止编造"), "prompt 应显式禁止编造");
    }

    @Test
    void 远期天气降级_注意事项追加再次确认提示() {
        System.out.println("""

                ========== 场景：3.10.2 远期天气 —— 周日超出预报窗口，注意事项追加降级提示 ==========""");
        stubSearch(1, 1, 0);
        stubWeather(false);
        FakeChatClient fake = new FakeChatClient(attempt -> goodGuide());
        RecordingSink sink = new RecordingSink();

        Map<String, Object> update = newNode(fake, sink).apply(new OverAllState(state()));
        GuideContent guide = guide(update);
        printGuide(guide);
        System.out.println("  ---- 注意事项尾段 ----");
        guide.getNotices().lines().forEach(l -> System.out.println("    " + l));

        assertTrue(fake.userMessages.get(0).contains("2026-12-06（周日）：无预报"), "远期日期应显式标注无预报");
        assertTrue(guide.getNotices().contains("暂无天气预报"), "注意事项应追加远期天气提示");
        assertTrue(guide.getNotices().contains("出行前一周再次确认"));
    }

    @Test
    void 外部工具失败_素材降级不阻断攻略生成() {
        System.out.println("""

                ========== 场景：3.10.1/3.10.2 外部服务失败 —— 搜索/天气异常均降级，不阻断行程 ==========""");
        when(searchTool.execute(any())).thenThrow(
                new com.tripmap.common.exception.ExternalApiException(
                        com.tripmap.common.result.ResultCode.EXTERNAL_SEARCH, "DeepSeek", true));
        when(weatherTool.execute(any())).thenThrow(
                new com.tripmap.common.exception.ExternalApiException(
                        com.tripmap.common.result.ResultCode.EXTERNAL_WEATHER, "QWeather", true));
        FakeChatClient fake = new FakeChatClient(attempt -> """
                ## 城市概览
                （无素材）

                ## 行程安排

                ### 第 1 天（2026-12-05 周六）

                上午先游灵隐寺，随后步行前往飞来峰。

                ### 第 2 天（2026-12-06 周日）

                上午参观浙江省博物馆。

                ## 注意事项
                （无素材）
                """);
        RecordingSink sink = new RecordingSink();

        Map<String, Object> update = newNode(fake, sink).apply(new OverAllState(state()));
        GuideContent guide = guide(update);
        printGuide(guide);
        System.out.println("  概览=" + guide.getCityOverview());

        assertTrue(guide.isFactsDegraded(), "搜索失败应向降级处理");
        assertTrue(guide.getNotices().contains("暂无天气预报"), "天气失败应追加不可用提示");
        assertEquals(GuideNode.NEXT_EVAL, update.get(StateKeys.NEXT_NODE), "素材降级不应阻断攻略生成");
    }
}
