package com.tripmap.graph.eval;

/**
 * LLM 软评分三维度（任务 3.11.2，设计说明书 §7.2）。
 *
 * <p>每个维度 1~5 分（5 最好），由 LLM-as-Judge 打分并给一句评语；
 * 维度分低于阈值时以对应 {@link EvalIssueType} 补一条可路由问题（3.11.4 局部修复）。</p>
 */
public enum SoftDimension {

    /** 偏好匹配度（对应问题类型 {@link EvalIssueType#PREFERENCE}） */
    PREFERENCE_MATCH("偏好匹配度", EvalIssueType.PREFERENCE),

    /** 节奏合理性（对应问题类型 {@link EvalIssueType#PACE}） */
    PACE("节奏合理性", EvalIssueType.PACE),

    /** 攻略可读性（对应问题类型 {@link EvalIssueType#GUIDE_READABILITY}） */
    GUIDE_READABILITY("攻略可读性", EvalIssueType.GUIDE_READABILITY);

    private final String label;

    private final EvalIssueType issueType;

    SoftDimension(String label, EvalIssueType issueType) {
        this.label = label;
        this.issueType = issueType;
    }

    public String getLabel() {
        return label;
    }

    /** 该维度低分时补的问题类型（回退路由按问题类型判定） */
    public EvalIssueType getIssueType() {
        return issueType;
    }
}
