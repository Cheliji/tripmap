package com.tripmap.graph.node.intent;

/**
 * 意图 verdict 枚举（任务 3.3.1，设计说明书 §5「意图校验分类（v1.6 细化）」）。
 *
 * <p>LLM 一次调用输出六类之一；<b>最终裁决权在代码</b>——CITY_UNSUPPORTED 由
 * 代码按白名单对 LLM 抽取的城市复核后可改判（两个方向都可能），LLM 不决定图走向。</p>
 */
public enum IntentType {

    /** 规划支持城市的行程 → 进入背景收集节点 */
    PLAN_SUPPORTED,

    /** 规划意图但城市不在白名单 → 拒绝文案（错误码 300001 口径：说明仅支持杭州） */
    CITY_UNSUPPORTED,

    /** 修改已有行程（预留枚举，MVP 无修改模块 → 引导重新规划；模块落地后仅改路由映射） */
    MODIFY_PLAN,

    /** 询问系统本身（你是谁/能干什么/怎么用）→ 系统自述回复 */
    SYSTEM_META,

    /** 旅游相关但非规划（美食/门票/攻略问答）→ 拒识 + 引导回规划，不开放自由问答 */
    TRAVEL_QA,

    /** 与旅游完全无关 → 拒绝 + 说明支持范围 */
    IRRELEVANT
}
