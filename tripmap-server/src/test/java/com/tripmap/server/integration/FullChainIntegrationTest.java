package com.tripmap.server.integration;

import com.tripmap.graph.eval.EvalIssue;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.server.dto.ChatTurn;
import com.tripmap.server.dto.TripResult;
import com.tripmap.server.service.ChatService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全链路联调测试（M3 任务 3.12，真实 LLM / 高德 / 和风 / DeepSeek 搜索 / MySQL / Redis）。
 *
 * <p>每个测试用例是一个独立 {@code @Test}，先 {@code MDC.put("testCase", ...)} 再跑图，
 * 使 logback 的 SiftingAppender 按 {@code logs/test-<case>.log} 分文件落盘（每个用例一个文件）。</p>
 *
 * <p>用例集：① 亲子 3 日 happy path　② 文化深度 2 日（必去锚定）　③ 休闲 3 日低预算（空偏好兜底）
 * ④ 多轮中断补全（3.4.3/3.4.4）　⑤ 非白名单城市拒绝（R1）。</p>
 */
@SpringBootTest
@ActiveProfiles("dev")
class FullChainIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(FullChainIntegrationTest.class);

    @Autowired
    private ChatService chatService;

    @BeforeAll
    static void ensureLogDir() throws Exception {
        Files.createDirectories(Path.of("logs"));
    }

    // ===================== ① 亲子 3 日 happy path =====================

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void case1_亲子游3日() {
        withCase("case1_亲子游3日", () -> {
            ChatTurn turn = chatService.start(
                    "我们一家三口（两个大人一个6岁小孩）2026年12月20日到12月22日去杭州玩三天，"
                            + "总预算5000元，必去西湖和杭州动物园，行程轻松一点适合小朋友");
            turn = continueUntilFinished(turn, List.of("就按这个安排，谢谢"));
            assertFinished(turn);
            assertNotNull(turn.getResult(), "规划成功应有 result");
            assertEquals(3, turn.getResult().getTimeline().getDays().size(), "3 日游应产出 3 天时间线");
            logResult(turn);
        });
    }

    // ===================== ② 文化深度 2 日（必去锚定） =====================

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void case2_文化深度2日() {
        withCase("case2_文化深度2日", () -> {
            ChatTurn turn = chatService.start(
                    "2026年12月24日到12月25日杭州两日游，两个成年人，预算3000元，"
                            + "必去灵隐寺和良渚博物院，喜欢人文历史古迹，行程不要太赶");
            turn = continueUntilFinished(turn, List.of("没有了，就这些"));
            assertFinished(turn);
            assertNotNull(turn.getResult(), "规划成功应有 result");
            assertEquals(2, turn.getResult().getTimeline().getDays().size(), "2 日游应产出 2 天时间线");
            logResult(turn);
        });
    }

    // ===================== ③ 休闲 3 日低预算（空偏好兜底） =====================

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void case3_休闲3日_低预算() {
        withCase("case3_休闲3日_低预算", () -> {
            ChatTurn turn = chatService.start(
                    "2026年12月20日到12月22日杭州三天，我一个人，预算2000元，随便逛逛，轻松休闲为主");
            turn = continueUntilFinished(turn, List.of("没有特别要求"));
            assertFinished(turn);
            assertNotNull(turn.getResult(), "规划成功应有 result");
            assertEquals(3, turn.getResult().getTimeline().getDays().size(), "3 日游应产出 3 天时间线");
            logResult(turn);
        });
    }

    // ===================== ④ 多轮中断补全（3.4.3/3.4.4） =====================

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void case4_多轮中断补全() {
        withCase("case4_多轮中断补全", () -> {
            ChatTurn first = chatService.start("杭州三日游");
            log.info("【首轮】finished={}，追问文案={}", first.isFinished(), first.getReply());
            assertTrue(!first.isFinished(), "首轮只给城市+天数，背景不完备应停在中断点追问");
            assertTrue(first.getReply() != null && !first.getReply().isEmpty(), "中断追问文案应非空");

            ChatTurn turn = chatService.answer(first.getSessionId(),
                    "2026年12月20日到12月22日，两个大人，预算3000元");
            turn = continueUntilFinished(turn, List.of("没有其他要求了"));
            assertFinished(turn);
            assertNotNull(turn.getResult(), "补全背景后应完成规划");
            assertEquals(3, turn.getResult().getTimeline().getDays().size(), "3 日游应产出 3 天时间线");
            logResult(turn);
        });
    }

    // ===================== ⑤ 非白名单城市拒绝（R1） =====================

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void case5_非白名单城市拒绝() {
        withCase("case5_非白名单城市拒绝", () -> {
            ChatTurn turn = chatService.start("北京五日游");
            log.info("【结果】finished={}，reply={}", turn.isFinished(), turn.getReply());
            assertTrue(turn.isFinished(), "非白名单城市应直接拒绝（R1 分支到 END）");
            assertNotNull(turn.getReply(), "拒绝应有分流文案");
            assertTrue(turn.getReply().contains("杭州"), "拒绝文案应说明仅支持杭州");
            assertEquals(null, turn.getResult(), "拒绝场景不应有行程结果");
        });
    }

    // ===================== 工具方法 =====================

    /** 未完成则按给定答案逐轮补全，最多 answers 轮 */
    private ChatTurn continueUntilFinished(ChatTurn turn, List<String> answers) {
        int i = 0;
        while (!turn.isFinished() && i < answers.size()) {
            log.info("【追问】{}", turn.getReply());
            turn = chatService.answer(turn.getSessionId(), answers.get(i++));
        }
        if (!turn.isFinished()) {
            log.warn("【警告】补全 {} 轮后仍未完成，最后回复={}", answers.size(), turn.getReply());
        }
        return turn;
    }

    private static void assertFinished(ChatTurn turn) {
        assertTrue(turn.isFinished(), "规划应完成（未完成时追问文案=" + turn.getReply() + "）");
    }

    private void withCase(String caseName, Runnable body) {
        MDC.put("testCase", caseName);
        log.info("==================== 用例开始：{} ====================", caseName);
        try {
            body.run();
            log.info("==================== 用例结束：{}（通过） ====================", caseName);
        } catch (Throwable t) {
            log.error("==================== 用例结束：{}（失败） ====================", caseName, t);
            throw t;
        } finally {
            MDC.remove("testCase");
        }
    }

    /** 人读日志：逐日时间线 + 评测结果 + 攻略摘要（对齐 AGENTS.md 测试定规） */
    private void logResult(ChatTurn turn) {
        TripResult r = turn.getResult();
        ItineraryTimeline timeline = r.getTimeline();
        log.info("---------- 时间线 ----------");
        for (ItineraryTimeline.DayTimeline day : timeline.getDays()) {
            StringBuilder sb = new StringBuilder();
            sb.append("第").append(day.getDaySeq()).append("天 ").append(day.getDate())
                    .append("（").append(day.getAreaSummary()).append("）通勤合计")
                    .append(day.getTotalCommuteMinutes()).append("min，替补")
                    .append(day.getSubstitutePoiIds() == null ? 0 : day.getSubstitutePoiIds().size())
                    .append(" 个：");
            if (day.getStops() != null) {
                for (ItineraryTimeline.Stop stop : day.getStops()) {
                    sb.append("\n    ").append(stop.getSeq()).append(". ").append(stop.getPoiName())
                            .append("（到达 ").append(stop.getArriveTime())
                            .append("，游玩 ").append(stop.getPlayDurationMinutes()).append("min）");
                }
            }
            log.info(sb.toString());
        }

        log.info("---------- 评测 ----------");
        if (r.getEval() != null) {
            log.info("通过={}，硬校验全过={}，软评分={}，重试={}，bestEffort={}",
                    r.getEval().isPassed(), r.getEval().isHardChecksPassed(),
                    r.getEval().getSoftScore() == null ? "未评分" : r.getEval().getSoftScore().toPlainString(),
                    r.getEval().getRetryCount(), r.getEval().isBestEffort());
            if (r.getEval().getHardChecks() != null) {
                r.getEval().getHardChecks().forEach(h -> log.info("  {} {}", h.getType().getLabel(),
                        h.isPassed() ? "通过" : "未通过：" + h.getDetail()));
            }
            if (r.getEval().getIssues() != null) {
                for (EvalIssue issue : r.getEval().getIssues()) {
                    log.info("  问题[{}] {}", issue.getType().getLabel(), issue.getDetail());
                }
            }
        } else {
            log.info("评测结果为 null");
        }

        log.info("---------- 攻略摘要 ----------");
        if (r.getGuide() != null && r.getGuide().getText() != null) {
            String text = r.getGuide().getText();
            log.info(text.length() <= 500 ? text : text.substring(0, 500) + "…（全文 {} 字）", text.length());
            log.info("引用来源 {} 条，事实素材降级={}，删除无来源句 {} 条",
                    r.getGuide().getSources() == null ? 0 : r.getGuide().getSources().size(),
                    r.getGuide().isFactsDegraded(),
                    r.getGuide().getRemovedSentences() == null ? 0 : r.getGuide().getRemovedSentences().size());
        } else {
            log.info("攻略为 null");
        }
    }
}
