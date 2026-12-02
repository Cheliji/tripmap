package com.tripmap.graph.edge;

/**
 * 图节点 id 常量（任务 3.12.1，图装配用）。
 *
 * <p>节点 id 是「节点自治路由」的接线锚点：各节点写进 {@code next_node} 的值
 * （见各节点 NEXT_* 常量）与本类注册的节点名一一对应，图装配时按此字符串连边。
 * 值必须与 {@code com.tripmap.graph.eval.EvalRoute} 的回退目标节点 id 保持一致
 * （评测回退路由经 {@code next_node} 回灌这些节点）。</p>
 *
 * <p>与 StateKeys 同款约定：节点/边代码一律经本常量类引用，禁止出现裸字符串。</p>
 */
public final class NodeIds {

    private NodeIds() {
    }

    /** 意图校验节点（拒绝分支 R1 起点；LLM 分类 + 代码白名单裁决） */
    public static final String INTENT_CHECK = "intent_check";

    /** 背景收集节点（多轮追问；完备后进候选筛选） */
    public static final String COLLECT_BACKGROUND = "collect_background";

    /**
     * 对话等待节点（任务 3.4.3/3.4.4）：纯占位中断点，本身无业务逻辑。
     * 背景未完备 / 候选筛选冲突 / 聚类不可行时经条件边路由到本节点，
     * {@code interruptBefore} 在此暂停等用户回答；恢复后固定边回到
     * {@link #COLLECT_BACKGROUND} 消费 {@code user_answer}。
     */
    public static final String AWAIT_ANSWER = "await_answer";

    /** 候选筛选节点（偏好解析 + 硬过滤 + 加权召回 + LLM 精筛 + 必去预检） */
    public static final String FILTER_CANDIDATES = "filter_candidates";

    /** 空间聚类节点（纯代码，CP-SAT 约束划分；通勤禁配回切环目标） */
    public static final String CLUSTER = "cluster";

    /** 日内编排节点（逐簇并发 LLM：簇内顺序 + 候选日期） */
    public static final String DAY_ARRANGE = "day_arrange";

    /** 日期编排节点（单次 LLM：簇↔日期双射，只做日期不改序） */
    public static final String DATE_ARRANGE = "date_arrange";

    /** 时间线组装节点（确定性代码装配；节奏问题回退目标） */
    public static final String TIMELINE = "timeline";

    /** 攻略生成节点（只叙述不改序；攻略可读性回退目标） */
    public static final String GUIDE = "guide";

    /** 评测节点（五项硬校验 + LLM 软评分 + 局部回退路由） */
    public static final String EVAL = "eval";
}
