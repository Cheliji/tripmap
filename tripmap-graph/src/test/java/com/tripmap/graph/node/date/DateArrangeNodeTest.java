package com.tripmap.graph.node.date;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.CandidateDate;
import com.tripmap.graph.state.DateMapping;
import com.tripmap.graph.state.DayArrangeResult;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.DayCluster;
import com.tripmap.tool.poi.PoiCandidate;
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

/**
 * 日期编排节点单测（任务 3.8.1）。
 *
 * <p>LLM 走 FakeChatClient（按该提问已被问次数分派响应，支持"先错后对"的重问脚本）。
 * 按 AGENTS.md 定规输出人读日志。</p>
 */
class DateArrangeNodeTest {

    /** 行程窗口：2026-12-05（周六）~ 2026-12-06（周日） */
    private static final LocalDate START = LocalDate.parse("2026-12-05");
    private static final LocalDate END = LocalDate.parse("2026-12-06");

    /** Fake LLM：按该提问被问次数分派响应；记录全部提问供断言 */
    static class FakeChatClient implements ChatClient {
        private final BiFunction<String, Integer, String> responder;
        private final AtomicInteger attempts = new AtomicInteger();
        final List<String> userMessages = Collections.synchronizedList(new ArrayList<>());

        FakeChatClient(BiFunction<String, Integer, String> responder) {
            this.responder = responder;
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            String first = context.messages().stream()
                    .filter(m -> m.role() == ChatMessage.Role.USER)
                    .findFirst().map(ChatMessage::content).orElse("");
            userMessages.add(first);
            int attempt = attempts.incrementAndGet();
            return new ChatResponse(responder.apply(first, attempt), "fake", "fake-model");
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

    private DateArrangeNode newNode(FakeChatClient fake) {
        return new DateArrangeNode(new StructuredChatClient(fake), new PromptStore());
    }

    private PoiCandidate poi(long id, String name) {
        return PoiCandidate.builder().id(id).name(name).category("人文古迹")
                .rating(new BigDecimal("4.6")).build();
    }

    /** 两簇样例：簇1 西湖线（室外为主），簇2 博物馆线（室内为主） */
    private Map<String, Object> state() {
        BackgroundSchema background = BackgroundSchema.builder()
                .adults(2).city("杭州").startDate(START).endDate(END)
                .budget(new BigDecimal("5000")).build();
        ClusterOutput clusters = ClusterOutput.builder()
                .clusters(List.of(
                        DayCluster.builder().clusterSeq(1).anchored(false)
                                .points(List.of(poi(101, "灵隐寺"), poi(102, "飞来峰"))).build(),
                        DayCluster.builder().clusterSeq(2).anchored(false)
                                .points(List.of(poi(201, "浙江博物馆"))).build()))
                .days(2).anchorGroupCount(0).build();
        List<DayArrangeResult> dayArrange = List.of(
                DayArrangeResult.builder().clusterSeq(1)
                        .orderedPoiIds(List.of(101L, 102L))
                        .candidateDates(List.of(
                                CandidateDate.builder().date(START).score(5).reason("周六晴好适合户外").build(),
                                CandidateDate.builder().date(END).score(2).reason("周日有雨，室外受影响大").build()))
                        .build(),
                DayArrangeResult.builder().clusterSeq(2)
                        .orderedPoiIds(List.of(201L))
                        .candidateDates(List.of(
                                CandidateDate.builder().date(START).score(3).reason("中性").build(),
                                CandidateDate.builder().date(END).score(4).reason("室内为主，雨天影响小").build()))
                        .build());
        return Map.of(
                StateKeys.BACKGROUND, background,
                StateKeys.CLUSTERS, clusters,
                StateKeys.DAY_ARRANGE, dayArrange);
    }

    @SuppressWarnings("unchecked")
    private DateMapping mapping(Map<String, Object> update) {
        return (DateMapping) update.get(StateKeys.DATE_MAPPING);
    }

    @Test
    void 双射分配_happyPath_按全局收益定日() {
        System.out.println("""

                ========== 场景：3.8.1 happy path —— 单次 LLM 全局定日（双射） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"assignments":[{"clusterSeq":1,"date":"2026-12-05"},{"clusterSeq":2,"date":"2026-12-06"}]}""");

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state()));

        DateMapping mapping = mapping(update);
        System.out.printf("  next_node = %s%n", update.get(StateKeys.NEXT_NODE));
        mapping.getClusterToDate().forEach((seq, date) ->
                System.out.printf("  簇%d → %s%n", seq, date));
        System.out.println("  ---- prompt 素材核对（评分与理由注入） ----");
        fake.userMessages.get(0).lines()
                .filter(l -> l.contains("簇 ") || l.contains("= "))
                .forEach(l -> System.out.println("    " + l));

        assertEquals(DateArrangeNode.NEXT_TIMELINE, update.get(StateKeys.NEXT_NODE));
        assertEquals(LocalDate.parse("2026-12-05"), mapping.getClusterToDate().get(1));
        assertEquals(LocalDate.parse("2026-12-06"), mapping.getClusterToDate().get(2));
        assertTrue(fake.userMessages.get(0).contains("周六晴好适合户外"), "推荐理由应注入 prompt");
        assertTrue(fake.userMessages.get(0).contains("2026-12-05（周六）"), "窗口日期应带星期标签");
    }

    @Test
    void 日期重复分配_双射校验_节点级重问() {
        System.out.println("""

                ========== 场景：3.8.1 双射校验 —— 两个簇抢同一天，节点级重问 ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> attempt == 1
                ? """
                  {"assignments":[{"clusterSeq":1,"date":"2026-12-05"},{"clusterSeq":2,"date":"2026-12-05"}]}"""
                : """
                  {"assignments":[{"clusterSeq":1,"date":"2026-12-05"},{"clusterSeq":2,"date":"2026-12-06"}]}""");

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state()));

        String reaskMsg = fake.userMessages.get(1);
        System.out.printf("  LLM 调用次数 = %d（预期 2：双射校验失败重问）%n", fake.userMessages.size());
        System.out.printf("  重问反馈摘录 = %s%n", reaskMsg.lines()
                .filter(l -> l.contains("被分配给多个簇")).findFirst().orElse("(未找到)").trim());

        assertEquals(2, fake.userMessages.size());
        assertTrue(reaskMsg.contains("【修正要求】"), "重问应携带修正要求");
        assertTrue(reaskMsg.contains("被分配给多个簇"), "反馈应指明日期重复");
        assertEquals(LocalDate.parse("2026-12-06"), mapping(update).getClusterToDate().get(2));
    }

    @Test
    void 日期超窗且簇遗漏_节点级重问_反馈逐项列出() {
        System.out.println("""

                ========== 场景：3.8.1 窗口校验 + 覆盖校验 —— 超窗日期 + 簇遗漏，重问 ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> attempt == 1
                ? """
                  {"assignments":[{"clusterSeq":1,"date":"2026-12-08"}]}"""
                : """
                  {"assignments":[{"clusterSeq":1,"date":"2026-12-05"},{"clusterSeq":2,"date":"2026-12-06"}]}""");

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state()));

        String reaskMsg = fake.userMessages.get(1);
        System.out.printf("  LLM 调用次数 = %d（预期 2）%n", fake.userMessages.size());
        reaskMsg.lines().filter(l -> l.contains("超出") || l.contains("缺少"))
                .forEach(l -> System.out.println("  反馈：" + l.trim()));

        assertEquals(2, fake.userMessages.size());
        assertTrue(reaskMsg.contains("超出行程窗口"), "反馈应指明日期超窗");
        assertTrue(reaskMsg.contains("缺少日期分配"), "反馈应指明簇遗漏");
        assertEquals(2, mapping(update).getClusterToDate().size());
    }

    @Test
    void 清单外簇编号_结构化封装拒绝重问() {
        System.out.println("""

                ========== 场景：3.8.1 清单外 clusterSeq —— 白名单拒绝（StructuredChatClient 内） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> attempt == 1
                ? """
                  {"assignments":[{"clusterSeq":1,"date":"2026-12-05"},{"clusterSeq":99,"date":"2026-12-06"}]}"""
                : """
                  {"assignments":[{"clusterSeq":1,"date":"2026-12-05"},{"clusterSeq":2,"date":"2026-12-06"}]}""");

        Map<String, Object> update = newNode(fake).apply(new OverAllState(state()));

        System.out.printf("  LLM 调用次数 = %d（预期 2：清单外编号拒绝后自我修正）%n", fake.userMessages.size());
        System.out.printf("  最终映射     = %s%n", mapping(update).getClusterToDate());

        assertEquals(2, fake.userMessages.size());
        assertEquals(LocalDate.parse("2026-12-06"), mapping(update).getClusterToDate().get(2));
    }

    @Test
    void 持续不合格_重问耗尽_抛外部服务异常不降级() {
        System.out.println("""

                ========== 场景：3.8.1 持续不合格 —— 重问耗尽抛 400004（不做降级兜底） ==========""");
        FakeChatClient fake = new FakeChatClient((msg, attempt) -> """
                {"assignments":[{"clusterSeq":1,"date":"2026-12-05"},{"clusterSeq":2,"date":"2026-12-05"}]}""");

        ExternalApiException e = assertThrows(ExternalApiException.class,
                () -> newNode(fake).apply(new OverAllState(state())));

        System.out.printf("  LLM 调用次数 = %d（预期 %d：首次 + 重问 %d 次）%n",
                fake.userMessages.size(), 1 + DateArrangeNode.MAX_REASK, DateArrangeNode.MAX_REASK);
        System.out.printf("  异常 code=%d，message=%s%n", e.getCode(), e.getMessage());

        assertEquals(1 + DateArrangeNode.MAX_REASK, fake.userMessages.size());
        assertEquals(400004, e.getCode());
        assertTrue(e.getMessage().contains("持续不合格"));
    }
}
