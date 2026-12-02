package com.tripmap.graph.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 软评分单维度得分（任务 3.11.2，设计说明书 §7.2）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SoftDimensionScore {

    /** 维度（偏好匹配度 / 节奏合理性 / 攻略可读性） */
    private SoftDimension dimension;

    /** 分数 1~5（5 最好） */
    private int score;

    /** LLM 一句评语 */
    private String comment;
}
