package com.tripmap.graph.node.date;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.common.llm.StructuredOutputSpec;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.llm.PromptKeys;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.CandidateDate;
import com.tripmap.graph.state.DateMapping;
import com.tripmap.graph.state.DayArrangeResult;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.graph.util.Weekdays;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.DayCluster;
import com.tripmap.tool.poi.PoiCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 日期编排节点（任务 3.8.1，设计说明书 v1.5 §6.3 两阶段编排链第二阶段）。
 *
 * <p><b>单次 LLM、全局视角</b>：收集全部簇的日内编排推荐（candidateDates 评分 + 理由），
 * 一次调用统一落实「簇 ↔ 日期」映射。权限边界与攻略节点「只叙述不改序」同款：
 * <b>只做日期编排</b>——输出契约里根本没有簇内顺序与景点字段，LLM 物理上无法
 * 改簇内顺序、无法跨簇挪景点；簇编号白名单回库校验，清单外编号直接拒绝重问。</p>
 *
 * <p><b>代码校验（双射）</b>：LLM 输出经节点级校验——每个簇恰好分配一次、窗口内
 * 每个日期恰好一个簇、日期限行程窗口内——不合格带原因重问（最多
 * {@value #MAX_REASK} 次），耗尽抛 400004（不做降级兜底，与 3.7.2 同口径：
 * Agent 项目 LLM 不可用则整体不可用）。</p>
 *
 * <p><b>输出</b>：{@link StateKeys#DATE_MAPPING}（{@link DateMapping}，按 clusterSeq
 * 升序）、{@link StateKeys#NEXT_NODE}（→ {@link #NEXT_TIMELINE}）。</p>
 */
public class DateArrangeNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(DateArrangeNode.class);

    /** 成功后的去向：时间线组装节点（3.9 落地，图装配时注册同名节点） */
    public static final String NEXT_TIMELINE = "timeline";

    /** 节点级重问次数（双射/日期窗口校验失败时；StructuredChatClient 内部 Schema/ID 重试之外的补充） */
    static final int MAX_REASK = 1;

    private final StructuredChatClient structuredChatClient;
    private final PromptStore promptStore;

    public DateArrangeNode(StructuredChatClient structuredChatClient, PromptStore promptStore) {
        this.structuredChatClient = structuredChatClient;
        this.promptStore = promptStore;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        BackgroundSchema background = readBackground(state);
        ClusterOutput clusters = readClusters(state);
        List<DayArrangeResult> dayArrange = readDayArrange(state);
        // 本节点只会在日内编排成功后运行，前置缺失属图装配错误，快速失败（不进对话环节）
        if (background == null || background.getStartDate() == null || background.getEndDate() == null
                || clusters == null || clusters.getClusters() == null || clusters.getClusters().isEmpty()
                || dayArrange == null || dayArrange.isEmpty()) {
            throw new IllegalStateException("日期编排前置条件不满足：背景/聚类/日内编排缺失（应由上游节点保证，属图装配错误）");
        }
        int dayCount = BackgroundRules.dayCount(background);
        List<LocalDate> window = IntStream.range(0, dayCount)
                .mapToObj(background.getStartDate()::plusDays)
                .toList();
        List<DayCluster> dayClusters = clusters.getClusters().stream()
                .sorted(Comparator.comparingInt(DayCluster::getClusterSeq))
                .toList();
        Map<Integer, DayArrangeResult> arrangeBySeq = dayArrange.stream()
                .collect(Collectors.toMap(DayArrangeResult::getClusterSeq, Function.identity(), (a, b) -> a));
        for (DayCluster cluster : dayClusters) {
            if (!arrangeBySeq.containsKey(cluster.getClusterSeq())) {
                throw new IllegalStateException(
                        "日期编排前置条件不满足：簇 " + cluster.getClusterSeq() + " 缺少日内编排结果（属图装配错误）");
            }
        }
        log.info("日期编排开始：{} 个簇，窗口={}~{}（{} 天）",
                dayClusters.size(), window.get(0), window.get(window.size() - 1), dayCount);

        String userMessage = buildUserMessage(dayClusters, arrangeBySeq, window);
        String system = promptStore.get(PromptKeys.DATE_ASSIGN);
        StructuredOutputSpec<DateArrangeProposal> spec = StructuredOutputSpec.<DateArrangeProposal>builder()
                .jsonSchema(promptStore.get(PromptKeys.DATE_ASSIGN_SCHEMA))
                .type(DateArrangeProposal.class)
                .idExtractor(p -> p.getAssignments() == null ? List.of()
                        : p.getAssignments().stream().map(a -> String.valueOf(a.getClusterSeq())).toList())
                .idWhitelist(dayClusters.stream().map(c -> String.valueOf(c.getClusterSeq())).toList())
                .maxRetries(1)   // 清单外 clusterSeq 拒绝重问一次
                .build();

        // 节点级校验环：双射（簇不重复不遗漏、日期不重复）+ 日期限窗口内；不合格带原因重问
        String feedback = null;
        for (int attempt = 1; attempt <= 1 + MAX_REASK; attempt++) {
            String message = feedback == null ? userMessage
                    : userMessage + "\n\n【修正要求】你上一次的输出存在以下问题，请逐项修正后重新输出：\n" + feedback;
            DateArrangeProposal proposal = structuredChatClient.chatStructured(system, message, spec);
            List<String> problems = validateAssignments(proposal, dayClusters, window);
            if (problems.isEmpty()) {
                DateMapping mapping = toMapping(proposal);
                log.info("日期编排结束：{}，路由 → {}", describeMapping(mapping), NEXT_TIMELINE);
                Map<String, Object> update = new HashMap<>();
                update.put(StateKeys.DATE_MAPPING, mapping);
                update.put(StateKeys.NEXT_NODE, NEXT_TIMELINE);
                return update;
            }
            feedback = String.join("\n", problems);
            log.warn("日期编排输出第 {}/{} 次未通过节点校验：{}", attempt, 1 + MAX_REASK, feedback);
        }
        throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                "日期编排输出持续不合格：" + feedback, "LLM", false);
    }

    // ===================== 输出校验（双射） =====================

    /**
     * 节点级校验：① 每个簇恰好分配一次（不重复——白名单已挡清单外编号、此处双保险；不遗漏）；
     * ② 日期限行程窗口内且每个日期恰好一个簇（簇数 = 天数由聚类工具契约保证，
     * 两条成立即构成双射）。
     *
     * @return 问题清单（空 = 通过），逐条作为重问反馈
     */
    static List<String> validateAssignments(DateArrangeProposal proposal,
                                            List<DayCluster> clusters,
                                            List<LocalDate> window) {
        List<String> problems = new ArrayList<>();
        List<DateArrangeProposal.Assignment> assignments =
                proposal.getAssignments() == null ? List.of() : proposal.getAssignments();
        Set<Integer> clusterSeqs = clusters.stream()
                .map(DayCluster::getClusterSeq)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<Integer> assignedClusters = new LinkedHashSet<>();
        Set<LocalDate> windowSet = new LinkedHashSet<>(window);
        Set<LocalDate> usedDates = new LinkedHashSet<>();
        for (DateArrangeProposal.Assignment assignment : assignments) {
            Integer seq = assignment.getClusterSeq();
            if (seq == null || !clusterSeqs.contains(seq)) {
                problems.add("clusterSeq 非法（不在输入簇清单内）：" + seq);
                continue;
            }
            if (!assignedClusters.add(seq)) {
                problems.add("簇 " + seq + " 被重复分配（每个簇恰好分配一次）");
            }
            final LocalDate date;
            try {
                date = LocalDate.parse(assignment.getDate() == null ? "" : assignment.getDate());
            } catch (RuntimeException e) {
                problems.add("日期格式非法（应为 yyyy-MM-dd）：" + assignment.getDate());
                continue;
            }
            if (!windowSet.contains(date)) {
                problems.add("日期超出行程窗口（" + window.get(0) + " ~ " + window.get(window.size() - 1) + "）：" + date);
            } else if (!usedDates.add(date)) {
                problems.add("日期 " + date + " 被分配给多个簇（每个日期恰好一个簇）");
            }
        }
        List<Integer> missing = clusterSeqs.stream().filter(seq -> !assignedClusters.contains(seq)).toList();
        if (!missing.isEmpty()) {
            problems.add("以下簇缺少日期分配：" + missing + "（assignments 必须覆盖全部簇）");
        }
        return problems;
    }

    /** 校验通过的 LLM 输出 → State 载体（按 clusterSeq 升序，双射已由校验保证） */
    private static DateMapping toMapping(DateArrangeProposal proposal) {
        Map<Integer, LocalDate> clusterToDate = new LinkedHashMap<>();
        proposal.getAssignments().stream()
                .sorted(Comparator.comparing(DateArrangeProposal.Assignment::getClusterSeq))
                .forEach(a -> clusterToDate.put(a.getClusterSeq(), LocalDate.parse(a.getDate())));
        return DateMapping.builder().clusterToDate(clusterToDate).build();
    }

    // ===================== prompt 素材组装 =====================

    /** 用户消息：行程窗口可用日期 + 各簇推荐评分（评分与理由是 LLM 决策的唯一依据） */
    private String buildUserMessage(List<DayCluster> dayClusters,
                                    Map<Integer, DayArrangeResult> arrangeBySeq,
                                    List<LocalDate> window) {
        StringBuilder sb = new StringBuilder();
        sb.append("【行程窗口】").append(window.get(0)).append(" ~ ").append(window.get(window.size() - 1))
                .append("，共 ").append(window.size()).append(" 天，可用日期：\n");
        for (LocalDate date : window) {
            sb.append("- ").append(date).append('（').append(Weekdays.label(date)).append("）\n");
        }
        sb.append("\n【各簇日内编排推荐】（评分 1~5，5=最适合；评分与理由来自日内编排节点，是你决策的唯一依据）\n");
        for (DayCluster cluster : dayClusters) {
            sb.append("簇 ").append(cluster.getClusterSeq())
                    .append("（").append(cluster.getPoints().size()).append(" 个景点：")
                    .append(cluster.getPoints().stream().map(PoiCandidate::getName)
                            .collect(Collectors.joining("、")))
                    .append("）：\n");
            arrangeBySeq.get(cluster.getClusterSeq()).getCandidateDates().stream()
                    .sorted(Comparator.comparing(CandidateDate::getDate))
                    .forEach(d -> sb.append("  ").append(d.getDate())
                            .append(" = ").append(d.getScore()).append(" 分（")
                            .append(d.getReason() == null ? "无理由" : d.getReason()).append("）\n"));
        }
        return sb.toString();
    }

    /** 日志用映射描述：簇1→2026-12-05（周六），… */
    private static String describeMapping(DateMapping mapping) {
        return mapping.getClusterToDate().entrySet().stream()
                .map(e -> "簇" + e.getKey() + "→" + e.getValue() + "（" + Weekdays.label(e.getValue()) + "）")
                .collect(Collectors.joining("，"));
    }

    // ===================== 工具方法 =====================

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

    /** 读聚类结果：兼容引擎反序列化可能给出的 Map 形态 */
    private ClusterOutput readClusters(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.CLUSTERS);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof ClusterOutput clusters) {
            return clusters;
        }
        log.warn("clusters 非 ClusterOutput 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 读日内编排结果：兼容引擎反序列化可能给出的形态（元素必须逐个为 DayArrangeResult） */
    private List<DayArrangeResult> readDayArrange(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.DAY_ARRANGE);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof List<?> list) {
            List<DayArrangeResult> results = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof DayArrangeResult result)) {
                    log.warn("day_arrange 元素非 DayArrangeResult 形态（{}），按缺失处理",
                            item == null ? "null" : item.getClass().getName());
                    return null;
                }
                results.add(result);
            }
            return results;
        }
        log.warn("day_arrange 非 List 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }
}
