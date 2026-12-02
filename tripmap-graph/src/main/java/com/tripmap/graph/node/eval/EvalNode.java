package com.tripmap.graph.node.eval;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.graph.eval.EvalConfig;
import com.tripmap.graph.eval.EvalIssue;
import com.tripmap.graph.eval.EvalRouter;
import com.tripmap.graph.eval.HardCheckReport;
import com.tripmap.graph.eval.HardCheckResult;
import com.tripmap.graph.eval.HardChecks;
import com.tripmap.graph.eval.SoftDimensionScore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.EvalResult;
import com.tripmap.graph.state.FixHint;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.poi.PoiSearchOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 评测节点（任务 3.11，设计说明书 §7）——五项硬校验 + LLM 软评分 + 局部回退路由。
 *
 * <p><b>流程</b>：</p>
 * <ol>
 *   <li><b>五项硬校验</b>（3.11.1，代码执行、零 Token，{@link HardChecks}）：预算加总 /
 *       日期覆盖 / 开放时间冲突 / 通勤指标 / 实体存在性；存在性经
 *       {@link PoiExistenceChecker} 查库（graph 零 Spring，接口注入）；</li>
 *   <li><b>LLM 软评分</b>（3.11.2，{@link SoftScoreJudge}）：仅当五项硬校验全过才调用
 *       （硬校验未过时短路，省一次 LLM 调用与 Token）；三维度分 + 结构化问题清单；
 *       低于达标线时以最低维度补一条可路由问题，保证"不达标自动局部修复"（§1.2）；</li>
 *   <li><b>问题清单 → 节点路由</b>（3.11.3，{@link EvalRouter}）：代码按
 *       {@link com.tripmap.graph.eval.EvalIssueType} 的确定性映射选回退目标，
 *       写 {@link StateKeys#FIX_HINT} + {@link StateKeys#NEXT_NODE}；</li>
 *   <li><b>局部修复循环与重试上限</b>（3.11.4）：{@link StateKeys#RETRY_COUNT} 累计，
 *       上限 {@link EvalConfig#getMaxRetries()}（默认 3）；超限或问题不可修复时<b>不再回退</b>，
 *       输出当前最优结果 + 未解决问题提示（{@link EvalResult#isBestEffort()}）；</li>
 *   <li>通过 → 写 {@link StateKeys#EVAL}，路由 {@link StateGraph#END}
 *       （END 组装读 timeline + guide + eval + background，无独立输出节点）。</li>
 * </ol>
 *
 * <p><b>软评分不可用</b>：LLM 调用失败（400004）时降级为"软评分缺失"，不因此否决
 * 硬校验结论（硬校验才是准绳，§7.1 零 Token 部分必须始终可用）。</p>
 */
public class EvalNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(EvalNode.class);

    private final SoftScoreJudge softScoreJudge;
    private final PoiExistenceChecker poiExistenceChecker;
    private final EvalConfig config;

    public EvalNode(SoftScoreJudge softScoreJudge,
                    PoiExistenceChecker poiExistenceChecker,
                    EvalConfig config) {
        this.softScoreJudge = softScoreJudge;
        this.poiExistenceChecker = poiExistenceChecker;
        this.config = config;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        BackgroundSchema background = readBackground(state);
        ItineraryTimeline timeline = readTimeline(state);
        PoiSearchOutput candidates = readCandidates(state);
        GuideContent guide = readGuide(state);
        // 本节点只会在攻略生成成功后运行，前置缺失属图装配错误，快速失败（不进对话环节）
        if (background == null || timeline == null || timeline.getDays() == null || timeline.getDays().isEmpty()
                || candidates == null || candidates.getCandidates() == null) {
            throw new IllegalStateException("评测前置条件不满足：背景/时间线/候选缺失（应由上游节点保证，属图装配错误）");
        }
        int retryCount = readRetryCount(state);
        Map<Long, PoiCandidate> poiById = candidates.getCandidates().stream()
                .filter(c -> c.getId() != null)
                .collect(Collectors.toMap(PoiCandidate::getId, Function.identity(), (a, b) -> a));
        Set<Long> timelinePoiIds = collectPoiIds(timeline);
        Set<Long> existingPoiIds = poiExistenceChecker.findNormalPoiIds(timelinePoiIds);

        log.info("评测开始：{} 天，{} 个 POI，已消耗重试 {}/{} 次",
                timeline.getDays().size(), timelinePoiIds.size(), retryCount, config.getMaxRetries());

        // ① 五项硬校验（零 Token）
        HardCheckReport report = HardChecks.evaluate(timeline, background, poiById, existingPoiIds, config);
        printHardChecks(report);

        // ② 软评分：硬校验未过则短路（零 Token）；LLM 不可用降级为未评分
        List<EvalIssue> issues = new ArrayList<>(report.getIssues());
        List<SoftDimensionScore> softScores = List.of();
        BigDecimal softScore = null;
        if (report.isPassed()) {
            try {
                SoftScoreJudge.SoftScoringResult soft = softScoreJudge.judge(background, timeline, guide);
                softScore = soft.score();
                softScores = soft.dimensions();
                issues.addAll(soft.issues());
                appendBelowThresholdIssue(soft, issues);
            } catch (ExternalApiException e) {
                log.warn("软评分 LLM 调用失败，按软评分缺失放行（硬校验结论为准）: {}", e.getMessage());
            }
        } else {
            log.info("硬校验未通过，跳过 LLM 软评分（零 Token 短路）");
        }

        boolean softPassed = softScore == null || softScore.compareTo(config.getMinSoftScore()) >= 0;
        boolean passed = report.isPassed() && softPassed && issues.isEmpty();
        EvalRouter.RoutingDecision decision = EvalRouter.route(issues);

        Map<String, Object> update = new HashMap<>();
        if (passed) {
            update.put(StateKeys.EVAL, EvalResult.builder()
                    .passed(true)
                    .hardChecksPassed(true)
                    .softScore(softScore)
                    .hardChecks(report.getResults())
                    .softScores(softScores)
                    .issues(List.of())
                    .unresolvedIssues(List.of())
                    .retryCount(0)
                    .bestEffort(false)
                    .routeNextNode(null)
                    .build());
            update.put(StateKeys.FIX_HINT, FixHint.none());
            update.put(StateKeys.RETRY_COUNT, 0);
            update.put(StateKeys.NEXT_NODE, StateGraph.END);
            log.info("评测通过：五项硬校验全过，软评分 {}（软评分{}），路由 → {}（END 组装 timeline+guide+eval+background）",
                    softScore == null ? "未评分" : softScore.toPlainString(),
                    softScores.isEmpty() ? "未执行" : SoftScoreJudge.describeDimensions(softScores),
                    StateGraph.END);
            return update;
        }

        // ③ 局部回退：只有可行动问题且未达重试上限才回退（禁止整轮重跑，§7.3）
        if (decision.routable() && retryCount < config.getMaxRetries()) {
            int nextRetry = retryCount + 1;
            update.put(StateKeys.EVAL, EvalResult.builder()
                    .passed(false)
                    .hardChecksPassed(report.isPassed())
                    .softScore(softScore)
                    .hardChecks(report.getResults())
                    .softScores(softScores)
                    .issues(List.copyOf(issues))
                    .unresolvedIssues(List.of())
                    .retryCount(nextRetry)
                    .bestEffort(false)
                    .routeNextNode(decision.nextNode())
                    .build());
            update.put(StateKeys.FIX_HINT, decision.fixHint());
            update.put(StateKeys.RETRY_COUNT, nextRetry);
            update.put(StateKeys.NEXT_NODE, decision.nextNode());
            log.info("评测未通过，局部回退 → {}（第 {}/{} 次），修复类型={}，修复提示={}",
                    decision.nextNode(), nextRetry, config.getMaxRetries(),
                    decision.fixHint().getType(), decision.fixHint().getHint());
            return update;
        }

        // ④ 重试超限 / 问题不可修复：输出当前最优 + 未解决问题提示（§7.3）
        List<EvalIssue> unresolved = EvalRouter.distinct(issues);
        update.put(StateKeys.EVAL, EvalResult.builder()
                .passed(false)
                .hardChecksPassed(report.isPassed())
                .softScore(softScore)
                .hardChecks(report.getResults())
                .softScores(softScores)
                .issues(List.copyOf(issues))
                .unresolvedIssues(unresolved)
                .retryCount(retryCount)
                .bestEffort(true)
                .routeNextNode(null)
                .build());
        update.put(StateKeys.FIX_HINT, FixHint.none());
        update.put(StateKeys.RETRY_COUNT, retryCount);
        update.put(StateKeys.NEXT_NODE, StateGraph.END);
        log.warn("评测未通过且无法继续局部修复（重试 {}/{}，可回退={}），输出当前最优结果，"
                        + "未解决问题 {} 条：{}",
                retryCount, config.getMaxRetries(), decision.routable(), unresolved.size(),
                unresolved.stream().map(i -> i.getType().getLabel() + "：" + i.getDetail()).toList());
        return update;
    }

    // ===================== 软评分达标线 =====================

    /**
     * 总分低于达标线时补一条可路由问题（§1.2"不达标自动局部修复"）：
     * 取最低维度对应的 {@link com.tripmap.graph.eval.EvalIssueType}，
     * 同类型问题已存在则不重复补（避免同一轮同一原因两条问题）。
     */
    private void appendBelowThresholdIssue(SoftScoreJudge.SoftScoringResult soft, List<EvalIssue> issues) {
        BigDecimal score = soft.score();
        if (score.compareTo(config.getMinSoftScore()) >= 0) {
            return;
        }
        SoftDimensionScore lowest = soft.dimensions().stream()
                .filter(d -> d.getScore() > 0)
                .min(Comparator.comparingInt(SoftDimensionScore::getScore))
                .orElse(null);
        if (lowest == null) {
            log.warn("软评分总分 {} 低于达标线 {}，但三维度均无有效分数，无法定位最低维度",
                    score.toPlainString(), config.getMinSoftScore().toPlainString());
            return;
        }
        var type = lowest.getDimension().getIssueType();
        boolean duplicated = issues.stream().anyMatch(issue -> issue.getType() == type);
        if (duplicated) {
            return;
        }
        issues.add(EvalIssue.builder()
                .type(type)
                .detail("软评分总分 " + score.toPlainString() + " 低于达标线 "
                        + config.getMinSoftScore().toPlainString() + "，最低维度「"
                        + lowest.getDimension().getLabel() + "」" + lowest.getScore() + " 分（"
                        + (lowest.getComment() == null ? "无评语" : lowest.getComment()) + "）")
                .relatedPoiIds(List.of())
                .forbiddenPairs(List.of())
                .hard(false)
                .build());
    }

    // ===================== 日志 =====================

    /** 五项硬校验人读报告（逐项计算摘要 + 违例明细） */
    private static void printHardChecks(HardCheckReport report) {
        String[] marks = {"①", "②", "③", "④", "⑤"};
        StringBuilder sb = new StringBuilder("\n---------- 五项硬校验 ----------\n");
        List<HardCheckResult> results = report.getResults();
        for (int i = 0; i < results.size(); i++) {
            HardCheckResult result = results.get(i);
            sb.append(marks[Math.min(i, marks.length - 1)]).append(' ')
                    .append(result.getType().getLabel()).append(' ')
                    .append(result.isPassed() ? "通过" : "未通过").append("：")
                    .append(result.getDetail() == null ? "" : result.getDetail()).append('\n');
            if (result.getViolations() != null) {
                result.getViolations().forEach(v -> sb.append("    ✗ ").append(v).append('\n'));
            }
        }
        sb.append("结论：").append(report.isPassed() ? "五项全过" : "存在硬校验违例").append('\n');
        log.info(sb.toString());
    }

    // ===================== 读取小件 =====================

    private static Set<Long> collectPoiIds(ItineraryTimeline timeline) {
        Set<Long> ids = new LinkedHashSet<>();
        for (ItineraryTimeline.DayTimeline day : timeline.getDays()) {
            if (day.getStops() == null) {
                continue;
            }
            for (ItineraryTimeline.Stop stop : day.getStops()) {
                if (stop.getPoiId() != null) {
                    ids.add(stop.getPoiId());
                }
            }
        }
        return ids;
    }

    /** 读已消耗重试次数（State 反序列化可能给出 Integer/Long/String，统一按数值解析） */
    private static int readRetryCount(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.RETRY_COUNT);
        if (raw.isEmpty() || raw.get() == null) {
            return 0;
        }
        Object value = raw.get();
        if (value instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        try {
            return Math.max(0, Integer.parseInt(String.valueOf(value).trim()));
        } catch (NumberFormatException e) {
            log.warn("retry_count 非数值形态（{}），按 0 处理", value);
            return 0;
        }
    }

    /** 读背景：兼容引擎反序列化可能给出的 Map 形态 */
    private BackgroundSchema readBackground(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.BACKGROUND);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof BackgroundSchema background) {
            return background;
        }
        log.warn("background 非 BackgroundSchema 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 读时间线：兼容引擎反序列化可能给出的 Map 形态 */
    private ItineraryTimeline readTimeline(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.TIMELINE);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof ItineraryTimeline timeline) {
            return timeline;
        }
        log.warn("timeline 非 ItineraryTimeline 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 读候选（站点元数据来源：门票/开放时段；缺失则相关校验按未知放行） */
    private PoiSearchOutput readCandidates(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.CANDIDATES);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof PoiSearchOutput candidates) {
            return candidates;
        }
        log.warn("candidates 非 PoiSearchOutput 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 读攻略（软评分「攻略可读性」素材，可缺失） */
    private GuideContent readGuide(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.GUIDE);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof GuideContent guide) {
            return guide;
        }
        log.warn("guide 非 GuideContent 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }
}
