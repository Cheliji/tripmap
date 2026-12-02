package com.tripmap.graph.eval;

import java.util.Arrays;
import java.util.Optional;

/**
 * 评测问题类型 → 回退路由的确定性映射（任务 3.11.3，设计说明书 §7.3）。
 *
 * <p><b>路由口径</b>：预算问题 → 候选筛选 / 时间线；通勤问题 → 聚类；
 * 开放时间问题 → 候选筛选（启用替补）。单一 {@code next_node} 只能选一个目标，
 * 故预算问题取<b>候选筛选</b>（先改选品、后改节奏：候选筛选重选更低门票组合，
 * 仍是超支再由时间线压缩）。</p>
 *
 * <p>软评分三维度的问题类型（偏好 / 节奏 / 攻略可读性）同样落到确定性路由；
 * {@link #ENTITY_EXISTENCE} / {@link #DATE_COVERAGE} 属数据或上游 bug，
 * 没有任何节点能"局部修复"它们，因此 route 为 null → 直接输出当前最优 + 未解决问题，
 * 不浪费重试次数。</p>
 *
 * <p>{@code priority} 数字越小越优先：先修上游结构问题（通勤 / 开放时间 / 预算），
 * 再修下游表达问题（偏好 / 节奏 / 攻略），避免下游重跑后又因结构问题再次回退。</p>
 */
public enum EvalIssueType {

    /** 通勤超时/占比超标：回聚类重解（注入禁配对） */
    COMMUTE("通勤问题", 1, HardCheckType.COMMUTE, EvalRoute.CLUSTER),

    /** 开放时间冲突：回候选筛选启用替补 */
    OPEN_HOURS("开放时间问题", 2, HardCheckType.OPEN_HOURS, EvalRoute.CANDIDATE_FILTER),

    /** 预算超支：回候选筛选改选品 */
    BUDGET("预算问题", 3, HardCheckType.BUDGET, EvalRoute.CANDIDATE_FILTER),

    /** 偏好不匹配（软评分）：回候选筛选重选 */
    PREFERENCE("偏好匹配问题", 4, null, EvalRoute.CANDIDATE_FILTER),

    /** 节奏不合理（软评分）：回时间线压缩/裁尾 */
    PACE("节奏问题", 5, null, EvalRoute.TIMELINE),

    /** 攻略可读性不足（软评分）：回攻略节点重写 */
    GUIDE_READABILITY("攻略可读性问题", 6, null, EvalRoute.GUIDE),

    /** 实体不存在/状态异常：无处可修（数据问题），不路由 */
    ENTITY_EXISTENCE("实体存在性问题", 7, HardCheckType.ENTITY_EXISTENCE, null),

    /** 日期覆盖不一致：上游 bug，不路由 */
    DATE_COVERAGE("日期覆盖问题", 8, HardCheckType.DATE_COVERAGE, null);

    private final String label;

    private final int priority;

    /** 对应硬校验项（软评分维度问题为 null） */
    private final HardCheckType hardCheckType;

    /** 回退目标节点（null = 不可局部修复，不路由） */
    private final EvalRoute route;

    EvalIssueType(String label, int priority, HardCheckType hardCheckType, EvalRoute route) {
        this.label = label;
        this.priority = priority;
        this.hardCheckType = hardCheckType;
        this.route = route;
    }

    public String getLabel() {
        return label;
    }

    public int getPriority() {
        return priority;
    }

    public HardCheckType getHardCheckType() {
        return hardCheckType;
    }

    public EvalRoute getRoute() {
        return route;
    }

    /** 码值（prompt/Schema 与软评分输出使用的稳定字符串）→ 类型；未知码值返回 empty（调用方 warn 跳过） */
    public static Optional<EvalIssueType> fromCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        String normalized = code.trim();
        return Arrays.stream(values())
                .filter(type -> type.name().equalsIgnoreCase(normalized))
                .findFirst();
    }
}
