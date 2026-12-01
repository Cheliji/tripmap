package com.tripmap.graph.node.candidate;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * 偏好解析的 LLM 结构化输出（任务 3.5.1，设计说明书 §6.1 第 2 步前置）。
 *
 * <p>节点内局部变量，不进 State：LLM 按<b>整份背景</b>输出标签/分类权重，供
 * {@code PoiSearchTool} 召回打分。取值 [-5, +5] 浮点（+5 强烈偏好 / -5 强烈排斥 /
 * 0 无所谓），未提及的键不输出（等价 0）。词表闭集校验与越界截断收敛在
 * {@code PoiRecallScorer}（本类只搬运，不做裁决）。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class PreferenceWeights {

    /** 标签权重：20 词表（PoiTagVocab）→ [-5, +5] 浮点；未提及不出现 */
    private Map<String, Double> tagWeights;

    /** 分类权重：8 分类中文标签（PoiCategory）→ [-5, +5] 浮点；未提及不出现 */
    private Map<String, Double> categoryWeights;
}
