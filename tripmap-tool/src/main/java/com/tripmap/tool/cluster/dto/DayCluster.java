package com.tripmap.tool.cluster.dto;

import com.tripmap.tool.poi.PoiCandidate;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 单日簇（任务 2.5 输出项）：一个区域对应的景点集合。
 *
 * <p><b>v1.5 语义修正（2026-11，设计说明书 v1.5 §6.3）</b>：{@link #clusterSeq} 仅为
 * 簇的稳定编号（按簇质心邻近关系贪心排序，保证同输入同输出、便于日志比对），
 * <b>不代表行程日期</b>。簇 ↔ 真实日期的映射由编排层决定（v1.5 起为 LLM 日内
 * 编排节点推荐 + 下游日期编排 Agent 落实，graph 层 3.6），消费方禁止按
 * {@code clusterSeq} 直接对应出行第 N 天。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DayCluster {

    /** 簇编号（1..k，稳定输出顺序，无日期语义） */
    private int clusterSeq;

    /** 簇内景点（保持输入候选顺序；簇内游览顺序由编排层 3.6 LLM 编排决定，本工具不排序） */
    private List<PoiCandidate> points;

    /** 簇质心纬度（锚定簇 = 必去组均值坐标，自由簇 = 成员均值坐标） */
    private double centroidLat;

    /** 簇质心经度 */
    private double centroidLng;

    /** 是否锚定簇（含必去景点组，划分时组内成员强制同簇、独占一簇） */
    private boolean anchored;
}
