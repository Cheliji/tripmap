package com.tripmap.graph.node.background;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/**
 * 背景抽取的 LLM 结构化输出载体（任务 3.4.2）。
 *
 * <p>语义：<b>只表达「本轮用户输入新增或修改了什么」</b>，字段为 null 表示「本轮未提及，
 * 沿用已收集的背景」；合并与合法性校验由代码完成（{@link BackgroundMerger}），
 * 因此本类只管搬运，不做裁决。</p>
 *
 * <p>日期用 String 承载（ISO yyyy-MM-dd），由代码解析——避免 Jackson 对 LocalDate
 * 的格式差异导致结构化输出整体判失败，解析失败按「本轮日期无效」处理并追问。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class BackgroundExtraction {

    /** 成人数量；本轮未提及为 null */
    private Integer adults;

    /** 儿童数量；本轮未提及为 null */
    private Integer children;

    /** 老人数量；本轮未提及为 null */
    private Integer elders;

    /** 出行开始日期（yyyy-MM-dd）；本轮未提及或无法确定时为 null */
    private String startDate;

    /** 出行结束日期（yyyy-MM-dd）；本轮未提及或无法确定时为 null */
    private String endDate;

    /** 目的地城市（市级规范中文名）；本轮未提及为 null */
    private String city;

    /** 目的地总预算（元，不含大交通与酒店）；本轮未提及为 null */
    private BigDecimal budget;

    /** 旅游偏好原话关键词/整句；本轮未提及为 null */
    private List<String> preferences;

    /** 必去景点原话名称（非 POI ID）；本轮未提及为 null */
    private List<String> mustVisitSpots;

    /** 自然语言追问（必填信息已齐全时为 null）；代码判定仍缺失时优先采用，为空则用模板兜底 */
    private String question;
}
