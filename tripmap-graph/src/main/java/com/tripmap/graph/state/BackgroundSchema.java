package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 背景 Schema 载体（任务 3.4.1 最终定稿，此处按设计说明书 §12 预置字段）。
 *
 * <p>State key：{@link StateKeys#BACKGROUND}；背景收集节点多轮追问增量补全，
 * 中断恢复依赖它延续已确认字段。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BackgroundSchema {

    /** 成人数量（人员构成，必填） */
    private Integer adults;

    /** 儿童数量（人员构成，必填） */
    private Integer children;

    /** 老人数量（人员构成，必填） */
    private Integer elders;

    /** 出行开始日期（必填，天气逐日映射与闭馆日校验的前提） */
    private LocalDate startDate;

    /** 出行结束日期（必填） */
    private LocalDate endDate;

    /** 目的地城市（白名单，必填，具体到市） */
    private String city;

    /** 目的地预算（元，必填，不含大交通与酒店） */
    private BigDecimal budget;

    /** 旅游偏好（多选：历史文化/自然/美食/亲子/购物/小众/轻松/紧凑） */
    private List<String> preferences;

    /** 必去景点 POI ID（可选，作为聚类锚点，候选筛选解析后回填） */
    private List<Long> mustVisitPoiIds;
}
