package com.tripmap.graph.node.guide;

import com.tripmap.graph.state.ItineraryTimeline;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 攻略顺序校验单测（任务 3.10.3）——纯函数，覆盖缺节/缺天/重复天/多天/缺景点/调换景点。
 *
 * <p>解析 + 校验串联测试：LLM 原文 → {@link GuideTextParser} → {@link GuideOrderValidator}，
 * 按 AGENTS.md 定规输出人读日志。</p>
 */
class GuideOrderValidatorTest {

    private static final LocalDate SAT = LocalDate.parse("2026-12-05");

    private ItineraryTimeline timeline() {
        return ItineraryTimeline.builder().days(List.of(
                ItineraryTimeline.DayTimeline.builder()
                        .daySeq(1).date(SAT)
                        .stops(List.of(
                                stop(1, 101L, "灵隐寺"),
                                stop(2, 102L, "飞来峰")))
                        .build())).build();
    }

    private ItineraryTimeline.Stop stop(int seq, long id, String name) {
        return ItineraryTimeline.Stop.builder()
                .seq(seq).poiId(id).poiName(name)
                .arriveTime(LocalTime.of(9, 0)).departTime(LocalTime.of(10, 0))
                .playDurationMinutes(60).commutePrevMinutes(0).waitMinutes(0)
                .build();
    }

    private void report(String scene, String raw) {
        List<String> problems = GuideOrderValidator.validate(GuideTextParser.parse(raw), timeline());
        System.out.println("\n===== 场景：" + scene + " =====");
        System.out.println("问题数=" + problems.size());
        problems.forEach(p -> System.out.println("  - " + p));
    }

    private static String guide(String itineraryBody, String extraDay) {
        return """
                ## 城市概览
                杭州湖山秀美。

                ## 行程安排

                ### 第 1 天（2026-12-05 周六）

                """ + itineraryBody + """

                """ + extraDay + """

                ## 注意事项
                出行前请核实开放情况。
                """;
    }

    @Test
    void 合规输出_零问题() {
        report("合规：三节齐全、天号对齐、顺序一致", guide("上午先游灵隐寺，随后步行前往飞来峰。", ""));
        assertTrue(GuideOrderValidator.validate(
                GuideTextParser.parse(guide("上午先游灵隐寺，随后步行前往飞来峰。", "")), timeline()).isEmpty());
    }

    @Test
    void 缺少小节_报三个二级标题缺失() {
        String raw = """
                ### 第 1 天（2026-12-05 周六）
                先灵隐寺，再飞来峰。
                """;
        List<String> problems = GuideOrderValidator.validate(GuideTextParser.parse(raw), timeline());
        System.out.println("\n===== 场景：缺少三个二级标题 =====");
        problems.forEach(p -> System.out.println("  - " + p));
        assertEquals(4, problems.size(), "三个二级节缺失 + 第 1 天小节不在「行程安排」下故无正文");
        assertTrue(problems.stream().anyMatch(p -> p.contains("城市概览")));
        assertTrue(problems.stream().anyMatch(p -> p.contains("注意事项")));
        assertTrue(problems.stream().anyMatch(p -> p.contains("缺少「### 第 1 天")));
    }

    @Test
    void 缺少当日小节_报缺天() {
        String raw = """
                ## 城市概览
                杭州湖山秀美。

                ## 行程安排

                ### 第 2 天（2026-12-06 周日）
                行程待定。

                ## 注意事项
                出行前请核实开放情况。
                """;
        List<String> problems = GuideOrderValidator.validate(GuideTextParser.parse(raw), timeline());
        System.out.println("\n===== 场景：缺少第 1 天小节 / 多出第 2 天 =====");
        problems.forEach(p -> System.out.println("  - " + p));
        assertEquals(2, problems.size());
        assertTrue(problems.stream().anyMatch(p -> p.contains("缺少「### 第 1 天")));
        assertTrue(problems.stream().anyMatch(p -> p.contains("不在行程内")));
    }

    @Test
    void 重复天号_报重复小节() {
        String raw = guide("先灵隐寺，再飞来峰。",
                "### 第 1 天（again）\n重复的一天。");
        List<String> problems = GuideOrderValidator.validate(GuideTextParser.parse(raw), timeline());
        System.out.println("\n===== 场景：第 1 天小节重复 =====");
        problems.forEach(p -> System.out.println("  - " + p));
        assertTrue(problems.stream().anyMatch(p -> p.contains("小节重复出现")));
    }

    @Test
    void 景点顺序被调换_报顺序不一致() {
        String raw = guide("上午先登飞来峰，再回灵隐寺。", "");
        List<String> problems = GuideOrderValidator.validate(GuideTextParser.parse(raw), timeline());
        System.out.println("\n===== 场景：景点顺序被调换 =====");
        problems.forEach(p -> System.out.println("  - " + p));
        assertEquals(1, problems.size());
        assertTrue(problems.get(0).contains("出现顺序与计划不一致"));
        assertTrue(problems.get(0).contains("灵隐寺 → 飞来峰"), "应回显计划顺序，便于模型修正");
    }

    @Test
    void 景点被删减_报不得删减() {
        String raw = guide("上午游览灵隐寺，山色清幽。", "");
        List<String> problems = GuideOrderValidator.validate(GuideTextParser.parse(raw), timeline());
        System.out.println("\n===== 场景：删掉一个景点 =====");
        problems.forEach(p -> System.out.println("  - " + p));
        assertEquals(1, problems.size());
        assertTrue(problems.get(0).contains("未提及「飞来峰」"));
        assertTrue(problems.get(0).contains("不得删减"));
    }
}
