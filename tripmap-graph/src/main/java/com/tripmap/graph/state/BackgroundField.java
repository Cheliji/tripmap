package com.tripmap.graph.state;

import lombok.Getter;

import java.util.List;

/**
 * 背景收集的字段枚举（任务 3.4.1，设计说明书 §12）。
 *
 * <p>「是否缺失」一律由代码按本枚举判定（{@link BackgroundRules}），LLM 只负责抽取字段值
 * 与生成自然语言追问；缺什么不由 LLM 说了算。</p>
 */
@Getter
public enum BackgroundField {

    /** 人员构成：成人/儿童/老人，任一类已知且合计 ≥ 1 即视为已确认 */
    PEOPLE("人员构成", true),

    /** 出行起止日期：必须能落到具体公历日期（"三天"不算完备） */
    DATE_RANGE("出行起止日期", true),

    /** 目的地：市级城市，须在白名单内 */
    CITY("目的地", true),

    /** 目的地预算：总额，不含大交通与酒店 */
    BUDGET("预算", true),

    /** 旅游偏好（非必填，追问时顺带提及） */
    PREFERENCES("旅游偏好", false),

    /** 必去景点（非必填，追问时顺带提及） */
    MUST_VISIT("必去景点", false);

    /** 中文标签（追问文案与日志展示用） */
    private final String label;

    /** 是否必填（必填项缺失 → 不得进入下一节点） */
    private final boolean required;

    BackgroundField(String label, boolean required) {
        this.label = label;
        this.required = required;
    }

    /** 全部必填字段（无输入时的整单追问用） */
    public static List<BackgroundField> requiredFields() {
        return List.of(PEOPLE, DATE_RANGE, CITY, BUDGET);
    }
}
