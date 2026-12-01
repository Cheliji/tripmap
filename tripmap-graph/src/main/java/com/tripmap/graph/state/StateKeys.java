package com.tripmap.graph.state;

/**
 * 全局 State 的 key 常量（任务 3.2.1，设计说明书 §5「全局 State 设计」）。
 *
 * <p>key 采用 snake_case（与 Spring AI Alibaba Graph 引擎惯例一致），
 * 节点代码一律经本常量类引用，禁止出现裸字符串。</p>
 *
 * <p>全 key 使用 Replace 合并策略（引擎默认策略），无 Append——消息历史不进 State，
 * 天气/通勤矩阵/偏好权重等事实素材按需调工具/查库取，详见设计说明书 §5。</p>
 */
public final class StateKeys {

    private StateKeys() {
    }

    // ===== ① 引擎机制 / 本轮 IO（8 key，intent_reply 为 3.3 新增，background_reply 为 3.4 新增，filter_reply 为 3.5 新增） =====

    /** 首轮自由文本（图执行入参） */
    public static final String USER_INPUT = "user_input";

    /** 中断恢复时的单条回答（updateState 注入，非消息历史，消费后置空） */
    public static final String USER_ANSWER = "user_answer";

    /** 节点自治路由，由代码决定（LLM 输出不得决定图走向） */
    public static final String NEXT_NODE = "next_node";

    /** 评测回退循环守卫（≤3，超限输出当前最优） */
    public static final String RETRY_COUNT = "retry_count";

    /** 回退修复提示：forbiddenPairs / 启用替补 / 预算修正 */
    public static final String FIX_HINT = "fix_hint";

    /** 意图校验分流回复（任务 3.3）：拒绝/引导/系统自述文案；通过时置空串，END 组装非空即返回 */
    public static final String INTENT_REPLY = "intent_reply";

    /**
     * 背景收集追问回复（任务 3.4）：自然语言追问文本，背景完备时置空串（同 threadId 复跑防残留）。
     * END 组装与 {@link #INTENT_REPLY} 同口径：非空即作为本轮回复返回。
     */
    public static final String BACKGROUND_REPLY = "background_reply";

    /**
     * 规划可行性回复（任务 3.5 候选筛选 / 3.6 聚类共用）：必去景点名称无法解析/闭馆日冲突/
     * 硬过滤冲突/聚类不可行（300002）时回到对话环节的说明文案；通过时置空串（同 threadId
     * 复跑防残留）。END 组装与 {@link #INTENT_REPLY} / {@link #BACKGROUND_REPLY} 同口径：
     * 非空即作为本轮回复返回。
     */
    public static final String FILTER_REPLY = "filter_reply";

    // ===== ② 业务结果（8 key） =====

    /** 背景 Schema（§12，多轮追问增量补全） */
    public static final String BACKGROUND = "background";

    /** 精选候选清单（PoiSearchOutput，来自 tripmap-tool） */
    public static final String CANDIDATES = "candidates";

    /** 空间聚类结果（ClusterOutput，来自 tripmap-tool） */
    public static final String CLUSTERS = "clusters";

    /** 逐簇日内编排（簇内有序 poiId + candidateDates） */
    public static final String DAY_ARRANGE = "day_arrange";

    /** 簇↔日期双射 */
    public static final String DATE_MAPPING = "date_mapping";

    /** 时间线组装成品 */
    public static final String TIMELINE = "timeline";

    /** 攻略全文 + 引用来源 */
    public static final String GUIDE = "guide";

    /** 评测结果（硬校验 + 软评分 + 问题清单） */
    public static final String EVAL = "eval";
}
