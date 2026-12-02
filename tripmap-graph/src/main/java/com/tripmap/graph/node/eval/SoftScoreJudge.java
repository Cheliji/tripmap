package com.tripmap.graph.node.eval;

import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.common.llm.StructuredOutputSpec;
import com.tripmap.graph.eval.EvalIssue;
import com.tripmap.graph.eval.EvalIssueType;
import com.tripmap.graph.eval.SoftDimension;
import com.tripmap.graph.eval.SoftDimensionScore;
import com.tripmap.graph.llm.PromptKeys;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.util.Weekdays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * LLM 软评分（任务 3.11.2，设计说明书 §7.2 LLM-as-Judge）。
 *
 * <p>输入 = 用户背景（含偏好原话）+ 已定时间线（站点/时刻/通勤）+ 攻略全文；
 * 输出 = 三维度分（偏好匹配度 / 节奏合理性 / 攻略可读性，各 1~5）+ 结构化问题清单。
 * 总分取三维度算术平均（等权，两位小数）。</p>
 *
 * <p><b>职责边界</b>：只打分与列问题，<b>不决定回退目标</b>——问题类别的路由由
 * {@code graph.eval.EvalRouter} 按代码口径裁决（LLM 不决定图走向）。</p>
 *
 * <p><b>事实约束</b>：prompt 明确"事实依据只来自输入材料"，评分是对已定行程的整体评价，
 * 不允许凭常识补充行程之外的事实。</p>
 */
public class SoftScoreJudge {

    private static final Logger log = LoggerFactory.getLogger(SoftScoreJudge.class);

    /** 攻略全文注入上限（字符）：控制 prompt 长度与耗时，超长截断（可读性只看表达质量，不需全文） */
    private static final int MAX_GUIDE_CHARS = 4000;

    private final StructuredChatClient structuredChatClient;
    private final PromptStore promptStore;

    public SoftScoreJudge(StructuredChatClient structuredChatClient, PromptStore promptStore) {
        this.structuredChatClient = structuredChatClient;
        this.promptStore = promptStore;
    }

    /**
     * 打分。
     *
     * @throws com.tripmap.common.exception.ExternalApiException 结构化输出持续不合格（由调用方降级处理）
     */
    public SoftScoringResult judge(BackgroundSchema background, ItineraryTimeline timeline, GuideContent guide) {
        String system = promptStore.get(PromptKeys.EVAL_SOFT);
        String userMessage = buildUserMessage(background, timeline, guide);
        EvalSoftScore raw = structuredChatClient.chatStructured(system, userMessage,
                StructuredOutputSpec.<EvalSoftScore>builder()
                        .jsonSchema(promptStore.get(PromptKeys.EVAL_SOFT_SCHEMA))
                        .type(EvalSoftScore.class)
                        .build());

        List<SoftDimensionScore> dimensions = List.of(
                toDimension(SoftDimension.PREFERENCE_MATCH, raw.getPreferenceMatch()),
                toDimension(SoftDimension.PACE, raw.getPace()),
                toDimension(SoftDimension.GUIDE_READABILITY, raw.getGuideReadability()));
        BigDecimal score = average(dimensions);
        List<EvalIssue> issues = toIssues(raw.getIssues());
        print(score, dimensions, issues);
        return new SoftScoringResult(score, dimensions, issues);
    }

    // ===================== 结果转换 =====================

    private static SoftDimensionScore toDimension(SoftDimension dimension, EvalSoftScore.Dimension raw) {
        if (raw == null) {
            // Schema required 已约束，这里只做防御（不因此拖垮整轮评测）
            log.warn("软评分缺少维度 {}，按 0 分计入（Schema 应已拦截）", dimension.getLabel());
            return new SoftDimensionScore(dimension, 0, "LLM 未给出该维度评分");
        }
        return new SoftDimensionScore(dimension, raw.getScore(), raw.getComment());
    }

    /** 总分 = 有效维度（分数 > 0）算术平均，两位小数；全无效返回 0（调用方按"未达标"处理） */
    static BigDecimal average(List<SoftDimensionScore> dimensions) {
        List<Integer> scores = dimensions.stream()
                .filter(d -> d.getScore() > 0)
                .map(SoftDimensionScore::getScore)
                .toList();
        if (scores.isEmpty()) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        int sum = scores.stream().mapToInt(Integer::intValue).sum();
        return BigDecimal.valueOf(sum)
                .divide(BigDecimal.valueOf(scores.size()), 2, RoundingMode.HALF_UP);
    }

    /** LLM 问题清单 → 结构化问题（类别码值白名单；未知码值 warn 跳过，不阻断评测） */
    private static List<EvalIssue> toIssues(List<EvalSoftScore.Issue> rawIssues) {
        if (rawIssues == null || rawIssues.isEmpty()) {
            return List.of();
        }
        List<EvalIssue> issues = new ArrayList<>();
        for (EvalSoftScore.Issue raw : rawIssues) {
            Optional<EvalIssueType> type = EvalIssueType.fromCode(raw.getCategory());
            if (type.isEmpty()) {
                log.warn("软评分问题类别非法（闭集外），已跳过：{} - {}", raw.getCategory(), raw.getDetail());
                continue;
            }
            if (raw.getDetail() == null || raw.getDetail().isBlank()) {
                continue;
            }
            issues.add(EvalIssue.builder()
                    .type(type.get())
                    .detail(raw.getDetail().trim())
                    .relatedPoiIds(List.of())
                    .forbiddenPairs(List.of())
                    .hard(false)
                    .build());
        }
        return List.copyOf(issues);
    }

    // ===================== prompt 素材组装 =====================

    /** 用户消息：背景 + 逐日时间线（含通勤/等待，节奏评价的事实依据）+ 攻略全文 */
    private static String buildUserMessage(BackgroundSchema background, ItineraryTimeline timeline,
                                           GuideContent guide) {
        StringBuilder sb = new StringBuilder();
        sb.append("【用户背景】").append(describe(background)).append("\n\n");
        sb.append("【已定行程时间线】（评价对象；请据此判断节奏，不要臆测材料之外的事实）\n");
        for (ItineraryTimeline.DayTimeline day : timeline.getDays()) {
            sb.append("第 ").append(day.getDaySeq()).append(" 天 ").append(day.getDate())
                    .append("（").append(Weekdays.label(day.getDate())).append("）");
            if (day.getAreaSummary() != null) {
                sb.append("【").append(day.getAreaSummary()).append("】");
            }
            sb.append("，通勤合计 ").append(nz(day.getTotalCommuteMinutes())).append(" 分钟\n");
            for (ItineraryTimeline.Stop stop : stopsOf(day)) {
                sb.append("  ").append(stop.getSeq()).append(". ").append(stop.getPoiName())
                        .append(" ").append(stop.getArriveTime()).append("~").append(stop.getDepartTime())
                        .append("（游玩 ").append(nz(stop.getPlayDurationMinutes())).append(" 分钟");
                if (stop.getCommutePrevMinutes() != null && stop.getCommutePrevMinutes() > 0) {
                    sb.append("，距上一站通勤 ").append(stop.getCommutePrevMinutes()).append(" 分钟");
                }
                if (stop.getWaitMinutes() != null && stop.getWaitMinutes() > 0) {
                    sb.append("，等待 ").append(stop.getWaitMinutes()).append(" 分钟");
                }
                sb.append("）\n");
            }
            if (day.getViolations() != null) {
                day.getViolations().forEach(v -> sb.append("  已知提示：").append(v).append('\n'));
            }
        }
        sb.append("\n【旅游攻略全文】\n");
        String text = guide == null || guide.getText() == null || guide.getText().isBlank()
                ? "（本次无攻略文本：攻略可读性维度按最低分给出，问题类别用 GUIDE_READABILITY）"
                : guide.getText().trim();
        sb.append(text.length() > MAX_GUIDE_CHARS ? text.substring(0, MAX_GUIDE_CHARS) + "\n…（全文过长已截断）" : text);
        return sb.toString();
    }

    private static String describe(BackgroundSchema background) {
        return "人员[成人=" + nz(background.getAdults())
                + "，儿童=" + nz(background.getChildren())
                + "，老人=" + nz(background.getElders()) + "]"
                + "，日期[" + background.getStartDate() + "~" + background.getEndDate() + "]"
                + "，目的地[" + background.getCity() + "]"
                + "，预算[" + background.getBudget() + "]"
                + "，偏好" + nullSafe(background.getPreferences())
                + "，必去" + nullSafe(background.getMustVisitSpots());
    }

    private static List<ItineraryTimeline.Stop> stopsOf(ItineraryTimeline.DayTimeline day) {
        return day.getStops() == null ? List.of() : day.getStops();
    }

    private static String nullSafe(List<String> values) {
        return values == null || values.isEmpty() ? "[]" : values.toString();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    // ===================== 日志 =====================

    /** 人读排版：三维度分数 + 总分 + 问题清单 */
    private static void print(BigDecimal score, List<SoftDimensionScore> dimensions, List<EvalIssue> issues) {
        StringBuilder sb = new StringBuilder("\n---------- LLM 软评分 ----------\n");
        sb.append(String.format("%-12s %-4s %s%n", "维度", "分数", "评语"));
        for (SoftDimensionScore d : dimensions) {
            sb.append(String.format("%-12s %-4d %s%n", d.getDimension().getLabel(), d.getScore(),
                    d.getComment() == null ? "" : d.getComment()));
        }
        sb.append("总分（等权平均）：").append(score.toPlainString()).append(" / 5\n");
        if (issues.isEmpty()) {
            sb.append("问题清单：无\n");
        } else {
            sb.append("问题清单：\n");
            for (EvalIssue issue : issues) {
                sb.append("  - [").append(issue.getType().name()).append("] ").append(issue.getDetail())
                        .append(" → 回退节点 ").append(issue.getType().getRoute() == null
                                ? "（不可修复）" : issue.getType().getRoute().getNodeId()).append('\n');
            }
        }
        log.info(sb.toString());
    }

    /**
     * 软评分结果。
     *
     * @param score      总分（1~5，两位小数）
     * @param dimensions 三维度明细
     * @param issues     结构化问题清单（类别已在闭集内）
     */
    public record SoftScoringResult(BigDecimal score,
                                    List<SoftDimensionScore> dimensions,
                                    List<EvalIssue> issues) {
    }

    /** 日志/结果页用：维度描述（测试与 EvalNode 复用） */
    public static String describeDimensions(List<SoftDimensionScore> dimensions) {
        return dimensions.stream()
                .map(d -> d.getDimension().getLabel() + " " + d.getScore() + " 分")
                .reduce((a, b) -> a + "，" + b)
                .orElse("无");
    }

}
