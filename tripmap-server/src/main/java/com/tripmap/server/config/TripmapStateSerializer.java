package com.tripmap.server.config;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.alibaba.cloud.ai.graph.state.AgentStateFactory;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * tripmap 专用 State 序列化器（M3 全链路联调）。
 *
 * <p>graph-core 默认的 Jackson 序列化器（{@code StateGraph.JacksonSerializer} →
 * {@link SpringAIJacksonStateSerializer}）使用裸 {@code new ObjectMapper()}，未注册
 * {@code JavaTimeModule}，导致 State 里 {@code java.time.LocalDate/LocalTime}（背景日期、
 * 时间线时刻）在 checkpoint 序列化时抛 {@code InvalidDefinitionException}。</p>
 *
 * <p>本类继承 {@link SpringAIJacksonStateSerializer}，构造后在其 {@code protected final
 * objectMapper} 上注册 {@link JavaTimeModule}（final 只禁止重赋值，允许在实例上注册模块），
 * 并关闭日期时间戳输出（ISO-8601 字符串，反序列化更稳）。</p>
 */
public class TripmapStateSerializer extends SpringAIJacksonStateSerializer {

    public TripmapStateSerializer(AgentStateFactory<OverAllState> stateFactory) {
        super(stateFactory);
        this.objectMapper.registerModule(new JavaTimeModule());
        this.objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }
}
