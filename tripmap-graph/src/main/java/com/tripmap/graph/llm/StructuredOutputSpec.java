package com.tripmap.graph.llm;

import lombok.Builder;
import lombok.Getter;

import java.util.Collection;
import java.util.function.Function;

/**
 * 结构化输出契约（M3 任务 3.1.2，设计说明书 §6.3「约束与校验」）
 *
 * <p>每个节点调用 LLM 前声明一份"输出合同"，Schema <b>同源两用</b>：
 * 一份注入 prompt 收窄模型自由度（请求侧），一份交给校验器机器裁决（解析侧），
 * 避免"prompt 说一套、代码验一套"两张皮。</p>
 *
 * <p>3.1 只交付校验机制，具体 Schema 归各节点任务声明
 * （如背景 Schema 字段口径由设计说明书 §12 钦定，任务 3.4.1 定义）。</p>
 *
 * <p>仅代码内 Builder 构建、无反射实例化场景，故不补无参构造
 * （AGENTS.md 第 6 节 Lombok 规则针对 EasyExcel/MyBatis/Spring 反射场景）。</p>
 *
 * @param <T> 结构化输出目标类型
 */
@Getter
@Builder
public class StructuredOutputSpec<T> {

    /** JSON Schema 文本（同源两用：注入 prompt + 本地机器校验依据） */
    private final String jsonSchema;

    /** 目标类型：Schema 校验通过后的 JSON 反序列化为该类型 */
    private final Class<T> type;

    /**
     * ID 引用提取器（可空）：从结果中提取所有事实性 ID（如 poiId 列表），供回库校验；
     * 与 {@link #idWhitelist} 同时配置才生效
     */
    private final Function<T, Collection<String>> idExtractor;

    /**
     * 合法 ID 白名单（可空）：上游工具给出的候选清单；
     * 清单外 ID（幻觉引用）直接拒绝（设计说明书 §6.3、AGENTS.md 第 1 节）
     */
    private final Collection<String> idWhitelist;

    /** 解析/校验失败后的自我修正重试次数（不含首次调用），默认 2 */
    @Builder.Default
    private final int maxRetries = 2;
}
