package com.tripmap.graph.node.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * LLM 软评分输出载体（任务 3.11.2，设计说明书 §7.2）。
 *
 * <p>与 {@code prompts.md} 的 {@code eval.soft.schema} 同源：Schema 注入 prompt 收窄自由度，
 * 本地 Schema 校验是最终裁决（{@code StructuredChatClient}）。字段与 Schema 严格同名，
 * Jackson 直接反序列化。</p>
 *
 * <p>{@link #issues} 的 {@code category} 取 {@link com.tripmap.graph.eval.EvalIssueType} 码值
 * （闭集：BUDGET / COMMUTE / OPEN_HOURS / PREFERENCE / PACE / GUIDE_READABILITY），
 * 由代码映射为回退路由，模型不决定回哪个节点。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalSoftScore {

    /** 偏好匹配度（1~5） */
    private Dimension preferenceMatch;

    /** 节奏合理性（1~5） */
    private Dimension pace;

    /** 攻略可读性（1~5） */
    private Dimension guideReadability;

    /** 结构化问题清单（确有依据才列，最多 10 条） */
    private List<Issue> issues;

    /** 单维度得分 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Dimension {

        /** 分数 1~5（5 最好） */
        private int score;

        /** 一句中文评语（不超过 80 字） */
        private String comment;
    }

    /** 单条问题 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Issue {

        /** 问题类别码值（闭集，见类注释） */
        private String category;

        /** 问题说明（不超过 120 字，含可执行修复方向） */
        private String detail;
    }
}
