package com.tripmap.tool.poi;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 必去景点冲突明细（任务 2.2.2 输出项，设计说明书 §6.1 可行性预检素材）。
 *
 * <p>候选筛选节点无需再自行查询全城 POI 来把 ID 反查成名称——检索工具在解析必去
 * 名称时即掌握名称与 ID 的对应关系，直接把冲突以「名称 + 原因」交给上游对话。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MustVisitConflict {

    /** 必去名称（用户原话；解析到库中时取库中名称） */
    private String name;

    /** 解析到的 POI ID；null = 名称未在库中解析到 */
    private Long poiId;

    /** 冲突原因（中文）：库中不存在 / 闭园或下架 / 门票超预算 / 建议时长超上限 */
    private String reason;
}
