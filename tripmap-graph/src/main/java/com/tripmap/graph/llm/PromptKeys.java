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
}
