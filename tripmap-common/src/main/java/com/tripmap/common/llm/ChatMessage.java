package com.tripmap.common.llm;

import java.util.Locale;
import java.util.Objects;

/**
 * LLM 对话消息（OpenAI 兼容协议角色模型）。
 *
 * <p>放 tripmap-common：统一 ChatClient 与各调用方（graph 编排层、tripmap-poi 离线脚本、
 * tripmap-tool 外部客户端）共用的消息载体。角色区分 system / user / assistant / tool，
 * 多轮对话以消息列表表达完整历史，不预设"只有 system + 一条 user"的单轮形态。</p>
 */
public record ChatMessage(Role role, String content) {

    /** OpenAI 兼容协议角色；序列化为小写（请求体口径） */
    public enum Role {
        SYSTEM, USER, ASSISTANT, TOOL;

        /** 协议请求体中的小写角色名 */
        public String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public ChatMessage {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(content, "content");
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

    public static ChatMessage tool(String content) {
        return new ChatMessage(Role.TOOL, content);
    }
}
