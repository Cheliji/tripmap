package com.tripmap.graph.eval;

/**
 * 五项硬校验枚举（任务 3.11.1，设计说明书 §7.1）。
 *
 * <p>代码执行、零 Token 成本；顺序与设计说明书 7.1 表格一致，
 * 报告与日志按此顺序输出，便于人工逐项核对。</p>
 */
public enum HardCheckType {

    /** ① 门票 + 餐饮估算 + 市内交通估算 ≤ 目的地预算 */
    BUDGET("预算加总"),

    /** ② 行程天数与起止日期完全一致，无重复无遗漏 */
    DATE_COVERAGE("日期覆盖"),

    /** ③ 景点开放时段与计划到访时段匹配（含闭馆日） */
    OPEN_HOURS("开放时间冲突"),

    /** ④ 当日任意相邻两点 ≤ 40 分钟；当日通勤占比 ≤ 30% */
    COMMUTE("通勤指标"),

    /** ⑤ 行程中所有 POI ID 均在库且状态正常 */
    ENTITY_EXISTENCE("实体存在性");

    private final String label;

    HardCheckType(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}
