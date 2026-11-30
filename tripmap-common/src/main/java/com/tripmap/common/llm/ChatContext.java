package com.tripmap.common.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * LLM 对话上下文建造器。
 *
 * <p>负责组装一次对话补全的完整消息列表，并在既有上下文之后追加附加内容——
 * 例如任务进度描述、待解决问题信息、结构化输出的自我修正反馈等。所有追加均按
 * {@link ChatMessage.Role} 区分角色，调用方不接触底层协议结构。</p>
 */
public final class ChatContext {

    private final List<ChatMessage> messages = new ArrayList<>();

    private ChatContext() {
    }

    /** 新建空上下文 */
    public static ChatContext create() {
        return new ChatContext();
    }

    /** 单轮便捷入口：system + user 两轮消息 */
    public static ChatContext of(String systemPrompt, String userMessage) {
        return create().system(systemPrompt).user(userMessage);
    }

    public ChatContext system(String content) {
        return add(ChatMessage.system(content));
    }

    public ChatContext user(String content) {
        return add(ChatMessage.user(content));
    }

    public ChatContext assistant(String content) {
        return add(ChatMessage.assistant(content));
    }

    public ChatContext tool(String content) {
        return add(ChatMessage.tool(content));
    }

    /**
     * 在上下文末尾追加附加内容（任务进度描述、问题信息等），默认以 user 角色加入。
     *
     * @param content 附加内容
     */
    public ChatContext append(String content) {
        return user(content);
    }

    /** 以指定角色在上下文末尾追加附加内容 */
    public ChatContext append(ChatMessage.Role role, String content) {
        return add(new ChatMessage(role, content));
    }

    /** 追加一条消息（自由组装多轮历史） */
    public ChatContext add(ChatMessage message) {
        messages.add(Objects.requireNonNull(message, "message"));
        return this;
    }

    /** 不可变快照：底层列表随追加继续增长，快照本身不可修改 */
    public List<ChatMessage> messages() {
        return List.copyOf(messages);
    }

    public int size() {
        return messages.size();
    }

    public boolean isEmpty() {
        return messages.isEmpty();
    }
}
