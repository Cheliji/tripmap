package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 逐簇日内编排结果（任务 3.6.2 定稿，设计说明书 §6.3 两阶段编排链第一阶段）。
 *
 * <p>State key：{@link StateKeys#DAY_ARRANGE}（值为 {@code List<DayArrangeResult>}）。
 * 每个簇一条；簇内顺序由 LLM 编排，候选日期供下游日期编排 Agent 统一定日，
 * 定日非首选时顺序不严格最优由硬校验 #3 兜底。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DayArrangeResult {

    /** 簇编号 clusterSeq（对应 ClusterOutput.DayCluster.clusterSeq，无日期语义） */
    private Integer clusterSeq;

    /** 簇内游览顺序（poiId 有序列表，不增不减，ID 回库校验后） */
    private List<Long> orderedPoiIds;

    /** 推荐日期候选（date 限行程窗口内，score 1~5） */
    private List<CandidateDate> candidateDates;
}
