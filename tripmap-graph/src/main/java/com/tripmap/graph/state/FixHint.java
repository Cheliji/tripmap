package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 回退修复提示（任务 3.8 定稿字段，设计说明书 §7.3 回退路由）。
 *
 * <p>State key：{@link StateKeys#FIX_HINT}。评测失败后由代码路由写入，
 * 供被回退目标节点（聚类/候选筛选/时间线）读取修复依据，禁止整轮重跑。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FixHint {

    /** 修复类型：通勤禁配对回灌聚类重解（3.6 聚类节点消费） */
    public static final String TYPE_FORBIDDEN_PAIRS = "FORBIDDEN_PAIRS";

    /** 修复类型：启用替补景点（候选筛选节点消费） */
    public static final String TYPE_SUBSTITUTE = "SUBSTITUTE";

    /** 修复类型：预算修正提示（候选筛选/时间线节点消费） */
    public static final String TYPE_BUDGET = "BUDGET";

    /**
     * 修复类型：偏好不匹配（任务 3.11.3 新增，候选筛选节点消费——按偏好权重重选品）。
     * 与 {@link #TYPE_SUBSTITUTE} 区分：替补是「换进当日备选点」，偏好问题是「整池重排优先级」。
     */
    public static final String TYPE_PREFERENCE = "PREFERENCE";

    /** 修复类型：节奏不合理（任务 3.11.3 新增，时间线节点消费——压缩节奏/裁尾） */
    public static final String TYPE_PACE = "PACE";

    /** 修复类型：攻略可读性不足（任务 3.11.3 新增，攻略节点消费——重写表达、不改序） */
    public static final String TYPE_GUIDE_READABILITY = "GUIDE_READABILITY";

    /**
     * 修复类型（3.8 定稿三类 + 3.11.3 软评分三类）：
     * FORBIDDEN_PAIRS / SUBSTITUTE / BUDGET / PREFERENCE / PACE / GUIDE_READABILITY。
     */
    private String type;

    /** 通勤禁配对（"idA:idB" 列表，type=FORBIDDEN_PAIRS 时回灌聚类重解） */
    private List<String> forbiddenPairIds;

    /** 替补景点 ID（type=SUBSTITUTE 时启用，§6.4 每簇 1~2 个替补） */
    private List<Long> substitutePoiIds;

    /** 修复说明（type=BUDGET 时为预算修正提示） */
    private String hint;

    /**
     * 空提示：State 引擎禁止 null 值，节点消费完修复提示后以本实例占位，
     * 表达「无修复提示」（防止同 threadId 复跑时旧提示被重复应用）。
     */
    public static FixHint none() {
        return new FixHint();
    }
}
