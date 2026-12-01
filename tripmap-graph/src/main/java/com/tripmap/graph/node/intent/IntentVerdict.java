package com.tripmap.graph.node.intent;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 意图分类结构化输出（LLM 一次调用的返回载体，任务 3.3.1）。
 *
 * <p>字段与 prompts.md 中 {@code intent.classify.schema} 一一对应；
 * Jackson 反序列化依赖无参构造，Lombok 四注解齐备。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IntentVerdict {

    /** 意图类别（JSON Schema enum 约束为六值之一，见 {@link IntentType}） */
    private String intent;

    /** 抽取的目的地城市（规范中文名、不带"市"后缀）；非规划意图或无法推断为 null */
    private String city;

    /** 一句中文分类依据（观测/排障用） */
    private String reason;
}
