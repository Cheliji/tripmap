package com.tripmap.graph.llm;

/**
 * prompts.md 分节 key 常量（AGENTS.md §6「Prompt 统一管理」）。
 *
 * <p>节点引用 prompt 一律经本常量类，禁止裸字符串；
 * key 与 {@code tripmap-graph/src/main/resources/prompts.md} 中 {@code ## [key]} 分节一一对应。</p>
 */
public final class PromptKeys {

    private PromptKeys() {
    }

    /** 意图校验节点：六类意图分类 system prompt（含 few-shot，占位符 {supportedCities}） */
    public static final String INTENT_CLASSIFY = "intent.classify";

    /** 意图校验节点：verdict 输出 JSON Schema（同源两用：注入 prompt + 本地机器校验） */
    public static final String INTENT_CLASSIFY_SCHEMA = "intent.classify.schema";

    /** 背景收集节点：字段增量抽取 + 自然语言追问 system prompt（占位符 {today}/{supportedCities}/{existingBackground}） */
    public static final String BACKGROUND_EXTRACT = "background.extract";

    /** 背景收集节点：抽取输出 JSON Schema（同源两用） */
    public static final String BACKGROUND_EXTRACT_SCHEMA = "background.extract.schema";

    /** 候选筛选节点：偏好权重解析 system prompt（占位符 {tagVocab}/{categoryVocab}） */
    public static final String CANDIDATE_PREF = "candidate.pref";

    /** 候选筛选节点：偏好权重输出 JSON Schema（同源两用） */
    public static final String CANDIDATE_PREF_SCHEMA = "candidate.pref.schema";

    /** 候选筛选节点：受约束精筛 system prompt（占位符 {target}/{mustVisit}/{diverse}） */
    public static final String CANDIDATE_PICK = "candidate.pick";

    /** 候选筛选节点：精筛输出 JSON Schema（同源两用） */
    public static final String CANDIDATE_PICK_SCHEMA = "candidate.pick.schema";

    /** 日内编排节点：簇内顺序编排 + 候选日期评分 system prompt */
    public static final String ARRANGE_DAY = "arrange.day";

    /** 日内编排节点：编排输出 JSON Schema（同源两用） */
    public static final String ARRANGE_DAY_SCHEMA = "arrange.day.schema";

    /** 日期编排节点：簇↔日期全局分配 system prompt */
    public static final String DATE_ASSIGN = "date.assign";

    /** 日期编排节点：分配输出 JSON Schema（同源两用） */
    public static final String DATE_ASSIGN_SCHEMA = "date.assign.schema";

    /**
     * 攻略生成节点：攻略撰写 system prompt（TASKS 3.10.1/3.10.2：按已定顺序叙述、
     * 禁增删调换景点、事实必须引用联网搜索来源、输出三节 Markdown 格式）。
     */
    public static final String GUIDE_WRITE = "guide.write";

    /**
     * 评测节点：软评分 system prompt（TASKS 3.11.2：偏好匹配度/节奏合理性/攻略可读性
     * 三维度打分 + 结构化问题清单；问题类别闭集与 EvalIssueType 码值一致）。
     */
    public static final String EVAL_SOFT = "eval.soft";

    /** 评测节点：软评分输出 JSON Schema（同源两用） */
    public static final String EVAL_SOFT_SCHEMA = "eval.soft.schema";
}
