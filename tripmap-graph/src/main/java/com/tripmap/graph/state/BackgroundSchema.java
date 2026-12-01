package com.tripmap.graph.state;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 背景 Schema 载体（任务 3.4.1 定稿，设计说明书 §12）。
 *
 * <p>State key：{@link StateKeys#BACKGROUND}；背景收集节点多轮追问增量补全，
 * 中断恢复（3.4.3/3.4.4）依赖它延续已确认字段。</p>
 *
 * <p><b>必填口径（2026-12-01 定稿）</b>：人员构成、出行起止日期、目的地、预算四项必填；
 * 旅游偏好与必去景点非必填，仅在追问时提及。偏好权重不来自本节点——候选筛选节点
 * （3.5.1）按整份背景由 LLM 解析权重，本节点只保留用户原话。</p>
 *
 * <p>{@code null} 语义统一为「未知 / 未提及」；合并规则见
 * {@code com.tripmap.graph.node.background.BackgroundMerger}。</p>
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class BackgroundSchema {

    /** 成人数量（人员构成，必填；只给总人数时填此列，未区分的类别留 null） */
    private Integer adults;

    /** 儿童数量（人员构成，12 岁以下；未提及留 null） */
    private Integer children;

    /** 老人数量（人员构成，60 岁以上；未提及留 null） */
    private Integer elders;

    /** 出行开始日期（必填，天气逐日映射与闭馆日校验的前提） */
    private LocalDate startDate;

    /** 出行结束日期（必填） */
    private LocalDate endDate;

    /** 目的地城市（白名单，必填，具体到市） */
    private String city;

    /** 目的地预算（元，必填，总额，不含大交通与酒店） */
    private BigDecimal budget;

    /** 旅游偏好（非必填：用户原话关键词/整句，优先于结构化标签，权重交由 3.5 解析） */
    private List<String> preferences;

    /** 必去景点（非必填：用户原话名称，供 3.5 解析为 POI ID） */
    private List<String> mustVisitSpots;

    /** 必去景点 POI ID（可选，作为聚类锚点，候选筛选解析后回填） */
    private List<Long> mustVisitPoiIds;
}
