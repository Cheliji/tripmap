package com.tripmap.graph.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 五项硬校验汇总报告（任务 3.11.1）。
 *
 * <p>{@link #passed} 为五项全通过；{@link #issues} 为可路由/不可路由的问题清单
 * （与 {@link #results} 的违例一一对应，但按问题类型聚合，供 §7.3 路由使用）。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HardCheckReport {

    /** 五项硬校验是否全部通过 */
    private boolean passed;

    /** 逐项结果（顺序同设计说明书 §7.1 表格） */
    private List<HardCheckResult> results;

    /** 结构化问题清单（按类型聚合，含不可路由项） */
    private List<EvalIssue> issues;
}
