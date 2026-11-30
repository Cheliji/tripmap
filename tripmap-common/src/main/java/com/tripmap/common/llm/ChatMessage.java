package com.tripmap.common.llm;

import java.util.Locale;

/**
 * LLM 对话消息（OpenAI 兼容协议角色模型：system / user / assistant）
 *
 * <p>放 tripmap-common：tripmap-tool 传输层（DeepSeek 客户端）与 tripmap-graph
 * 统一抽象层（LlmChatClient）共用的消息载体，避免两层各建模型再做转换。</p>
 *
 * <p>多轮场景（背景收集中断/恢复、结构化输出自我修正重试）以消息列表表达完整
 * 对话历史，不预设"只有 system + 一条 user"的单轮形态。</p>
 */
public record ChatMessage(Role role, String content) {

    /** OpenAI 兼容协议角色；序列化为小写（请求体口径） */
    public enum Role {
        SYSTEM, USER, ASSISTANT;

        /** 协议请求体中的小写角色名 */
        public String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public static ChatMessage system(String content) {
        return new ChatMessage(Role.SYSTEM, content);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage(Role.USER, content);
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage(Role.ASSISTANT, content);
    }
}
