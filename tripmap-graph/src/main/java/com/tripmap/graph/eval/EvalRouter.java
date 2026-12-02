package com.tripmap.graph.eval;

import com.tripmap.graph.state.FixHint;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 问题清单 → 节点路由（任务 3.11.3，设计说明书 §7.3）。
 *
 * <p><b>确定性决策</b>：LLM 只产出"修什么"（问题清单），"回哪个节点"由本类按
 * {@link EvalIssueType#getRoute()} 决定，模型不参与图走向（AGENTS.md 原则）。</p>
 *
 * <p><b>单目标口径</b>：全局 State 只有一个 {@code next_node}，故一轮只回退一个节点，
 * 取 {@link EvalIssueType#getPriority()} 最小者（先结构、后表达）；同一目标类型的多条问题
 * 合并成一份 {@link FixHint}（禁配表/替补清单/修复说明）。</p>
 *
 * <p><b>可行动性</b>：通勤问题必须带非空禁配对才路由——聚类是纯代码确定性节点，
 * 没有禁配依据的重解必然产出同一划分，白耗一轮（占比超标但无超限点对时按不可修复处理）。</p>
 *
 * <p><b>目标节点对 fix_hint 的消费</b>：聚类已消费 {@code FORBIDDEN_PAIRS}（3.6）；
 * 候选筛选 / 时间线 / 攻略对 {@code SUBSTITUTE / BUDGET / PREFERENCE / PACE / GUIDE_READABILITY}
 * 的消费在 3.12 联调按需接线（当前只写提示，不影响路由正确性与重试上限）。</p>
 */
public final class EvalRouter {

    private EvalRouter() {
    }

    /**
     * 按问题清单决定回退目标。
     *
     * @param issues 本轮全部问题（硬校验 + 软评分）
     * @return 路由决策；无可行动问题时 {@link RoutingDecision#routable()} 为 false
     */
    public static RoutingDecision route(List<EvalIssue> issues) {
        if (issues == null || issues.isEmpty()) {
            return new RoutingDecision(null, null);
        }
        List<EvalIssue> actionable = issues.stream()
                .filter(EvalRouter::isActionable)
                .sorted(Comparator.comparingInt(issue -> issue.getType().getPriority()))
                .toList();
        if (actionable.isEmpty()) {
            return new RoutingDecision(null, null);
        }
        EvalIssueType type = actionable.get(0).getType();
        List<EvalIssue> sameType = issues.stream()
                .filter(issue -> issue.getType() == type)
                .toList();
        return new RoutingDecision(type.getRoute(), buildFixHint(type, sameType));
    }

    /** 问题是否可路由到节点修复（有目标 + 有可行动依据） */
    static boolean isActionable(EvalIssue issue) {
        if (issue == null || issue.getType() == null || issue.getType().getRoute() == null) {
            return false;
        }
        if (issue.getType() == EvalIssueType.COMMUTE) {
            // 无禁配对的通勤问题回聚类只会得到同一划分（确定性节点），不浪费重试次数
            return issue.getForbiddenPairs() != null && !issue.getForbiddenPairs().isEmpty();
        }
        return true;
    }

    /** 同类问题 → 修复提示（禁配表 / 替补清单 / 预算与偏好说明） */
    private static FixHint buildFixHint(EvalIssueType type, List<EvalIssue> sameType) {
        String hint = sameType.stream()
                .map(EvalIssue::getDetail)
                .filter(detail -> detail != null && !detail.isBlank())
                .collect(Collectors.joining("；"));
        List<String> forbiddenPairs = sameType.stream()
                .filter(issue -> issue.getForbiddenPairs() != null)
                .flatMap(issue -> issue.getForbiddenPairs().stream())
                .distinct()
                .toList();
        List<Long> poiIds = new ArrayList<>(sameType.stream()
                .filter(issue -> issue.getRelatedPoiIds() != null)
                .flatMap(issue -> issue.getRelatedPoiIds().stream())
                .collect(Collectors.toCollection(LinkedHashSet::new)));
        return switch (type) {
            case COMMUTE -> FixHint.builder()
                    .type(FixHint.TYPE_FORBIDDEN_PAIRS)
                    .forbiddenPairIds(forbiddenPairs)
                    .hint(hint)
                    .build();
            case OPEN_HOURS -> FixHint.builder()
                    .type(FixHint.TYPE_SUBSTITUTE)
                    .substitutePoiIds(poiIds)
                    .hint(hint)
                    .build();
            case BUDGET -> FixHint.builder()
                    .type(FixHint.TYPE_BUDGET)
                    .hint(hint)
                    .build();
            case PREFERENCE -> FixHint.builder()
                    .type(FixHint.TYPE_PREFERENCE)
                    .hint(hint)
                    .build();
            case PACE -> FixHint.builder()
                    .type(FixHint.TYPE_PACE)
                    .hint(hint)
                    .build();
            case GUIDE_READABILITY -> FixHint.builder()
                    .type(FixHint.TYPE_GUIDE_READABILITY)
                    .hint(hint)
                    .build();
            // 不可路由类型已在 isActionable 中过滤，这里仅为编译完备
            case ENTITY_EXISTENCE, DATE_COVERAGE -> FixHint.none();
        };
    }

    /**
     * 路由决策：目标节点 + 修复提示。
     *
     * @param route   回退目标（null = 不回退，输出当前最优）
     * @param fixHint 交给目标节点的修复依据
     */
    public record RoutingDecision(EvalRoute route, FixHint fixHint) {

        public boolean routable() {
            return route != null;
        }

        /** next_node 取值（null = 不回退） */
        public String nextNode() {
            return route == null ? null : route.getNodeId();
        }
    }

    /** 未修复问题去重（日志/结果页展示用） */
    public static List<EvalIssue> distinct(List<EvalIssue> issues) {
        if (issues == null || issues.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        List<EvalIssue> distinct = new ArrayList<>();
        for (EvalIssue issue : issues) {
            String key = issue.getType() + "|" + issue.getDetail();
            if (seen.add(key)) {
                distinct.add(issue);
            }
        }
        return distinct;
    }
}
