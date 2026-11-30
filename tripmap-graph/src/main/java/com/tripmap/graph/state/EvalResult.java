package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/**
 * 评测结果载体（任务 3.8 定稿字段，设计说明书 §7）。
 *
 * <p>State key：{@link StateKeys#EVAL}。五项硬校验（代码执行、零 Token）+
 * LLM 软评分（偏好匹配度/节奏合理性/攻略可读性）+ 结构化问题清单；
 * 失败时经问题清单路由回对应节点局部修复，重试 ≤3 次。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalResult {

    /** 五项硬校验是否全部通过 */
    private boolean hardChecksPassed;

    /** LLM 软评分总分 */
    private BigDecimal softScore;

    /** 结构化问题清单（3.8 定稿为强类型：校验项 + 回退目标节点 + 修复提示） */
    private List<String> issues;

    // TODO 3.8：五项硬校验明细、软评分三维度、回退路由目标节点
}
