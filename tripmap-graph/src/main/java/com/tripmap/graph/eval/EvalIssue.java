package com.tripmap.graph.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 结构化问题清单项（任务 3.11.2 / 3.11.3，设计说明书 §7.2 / §7.3）。
 *
 * <p>硬校验与 LLM 软评分共用同一种问题载体：类型决定回退路由（{@link EvalIssueType#getRoute()}），
 * {@link #detail} 是可读原因（直接作为 {@code fix_hint.hint} 交给目标节点）。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalIssue {

    /** 问题类型（决定回退目标节点与路由优先级） */
    private EvalIssueType type;

    /** 问题原因（中文，多问题以「；」连接；回退时作为修复提示） */
    private String detail;

    /**
     * 关联 POI ID：开放时间问题时为"应启用的替补"；实体存在性问题时为"库中缺失的 ID"；
     * 通勤问题时为超限点对两端（供聚类重解参考）。
     */
    private List<Long> relatedPoiIds;

    /** 通勤禁配对（"idA:idB"，回灌聚类 {@code forbiddenPairs}；仅通勤问题非空） */
    private List<String> forbiddenPairs;

    /** 是否由硬校验发现（false = LLM 软评分发现） */
    private boolean hard;
}
