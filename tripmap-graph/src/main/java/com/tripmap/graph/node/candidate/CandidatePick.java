package com.tripmap.graph.node.candidate;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * LLM 受约束精筛的结构化输出（任务 3.5.1 第 3 步，设计说明书 §6.1）。
 *
 * <p>{@code poiIds} 仅允许来自候选清单（经 ID 回库校验），清单外 ID 直接拒绝。
 * 顺序不承载语义（聚类对顺序不敏感），保留 LLM 给出顺序供日志与人工核对。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class CandidatePick {

    /** 精选出的 POI ID 列表（须全部在候选清单内） */
    private List<Long> poiIds;
}
