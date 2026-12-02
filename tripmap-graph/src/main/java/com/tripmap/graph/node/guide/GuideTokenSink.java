package com.tripmap.graph.node.guide;

/**
 * 攻略 token 流接收端（任务 3.10.4：token stream，供 SSE {@code token_stream} 使用）。
 *
 * <p>节点只负责"产出一段就交给接收端"，不感知传输层：M4 SSE 接入（TASKS 4.2.1）
 * 把 {@link #onToken(String)} 映射为 {@code token_stream} 事件、把
 * {@link #onRestart(String)} 映射为 {@code validation_issue} 事件（前端清空
 * 已渲染文本后继续接收新一轮增量）。</p>
 *
 * <p><b>重生成语义</b>：顺序校验不合格时节点会整段重生成（TASKS 3.10.3 ≤2 次），
 * 此时先回调 {@link #onRestart(String)} 再推送新一轮 token——调用方必须丢弃
 * 前一轮已渲染内容，否则会看到拼接两遍的攻略。图装配（3.12）时按 threadId
 * 路由到对应 SSE 连接。</p>
 */
public interface GuideTokenSink {

    /** 空接收端（单测/非 SSE 场景直接丢弃增量，全文仍由 State 承担） */
    GuideTokenSink NOOP = new GuideTokenSink() {
        @Override
        public void onToken(String delta) {
            // 非流式消费场景：无需推送
        }

        @Override
        public void onRestart(String reason) {
            // 无已渲染内容，无需清屏
        }
    };

    /** 接收一段增量文本（到达顺序即全文顺序） */
    void onToken(String delta);

    /**
     * 通知调用方丢弃已渲染内容并准备接收新一轮 token（重生成前调用）。
     *
     * @param reason 重生成原因（顺序不一致等可读中文，供前端提示条展示）
     */
    default void onRestart(String reason) {
        // 默认无动作：纯文本收集型接收端不需要清屏
    }
}
