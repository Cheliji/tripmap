package com.tripmap.graph.state;

import com.tripmap.graph.eval.EvalIssue;
import com.tripmap.graph.eval.HardCheckResult;
import com.tripmap.graph.eval.SoftDimensionScore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/**
 * 评测结果载体（任务 3.11 定稿，设计说明书 §7）。
 *
 * <p>State key：{@link StateKeys#EVAL}。五项硬校验（代码执行、零 Token）+
 * LLM 软评分（偏好匹配度/节奏合理性/攻略可读性）+ 结构化问题清单；
 * 失败时经问题清单路由回对应节点局部修复，全局重试 ≤3 次（{@link com.tripmap.graph.eval.EvalConfig}）。</p>
 *
 * <p><b>字段语义</b>：</p>
 * <ul>
 *   <li>{@link #passed}：本轮最终判定——硬校验全过 + 软评分达标 + 无遗留问题；</li>
 *   <li>{@link #hardChecksPassed}：五项硬校验是否全过（零 Token 部分，结果页必须展示）；</li>
 *   <li>{@link #softScore}：LLM 软评分总分（1~5，三位小数内四舍五入两位）；null = 未评分
 *       （硬校验未过短路跳过 / LLM 不可用降级）；</li>
 *   <li>{@link #bestEffort}：重试超限或问题不可修复时=true，表示输出的是"当前最优 + 未解决问题提示"
 *       （设计说明书 §7.3）；</li>
 *   <li>{@link #retryCount}：本轮已消耗的全局重试次数（0~上限）；</li>
 *   <li>{@link #routeNextNode}：本轮回退目标节点（null = 不回退，END 组装结果）。</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalResult {

    /** 是否通过评测（硬校验 + 软评分 + 无遗留问题） */
    private boolean passed;

    /** 五项硬校验是否全部通过 */
    private boolean hardChecksPassed;

    /** LLM 软评分总分（1~5）；null = 未评分 */
    private BigDecimal softScore;

    /** 五项硬校验逐项结果（设计说明书 §7.1 顺序） */
    private List<HardCheckResult> hardChecks;

    /** 软评分三维度明细 */
    private List<SoftDimensionScore> softScores;

    /** 本轮发现的问题清单（硬校验 + 软评分，结构化） */
    private List<EvalIssue> issues;

    /** 未解决问题（仅 bestEffort=true 时非空；供结果页「未解决问题提示」展示，TASKS 4.3.4） */
    private List<EvalIssue> unresolvedIssues;

    /** 已消耗的全局重试次数 */
    private int retryCount;

    /** 是否属于"重试超限/不可修复"的当前最优输出 */
    private boolean bestEffort;

    /** 本轮回退目标节点 id（null = 不回退） */
    private String routeNextNode;
}
