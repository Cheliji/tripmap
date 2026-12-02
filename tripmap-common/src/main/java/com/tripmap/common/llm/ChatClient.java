package com.tripmap.common.llm;

import java.util.function.Consumer;

/**
 * 统一 LLM ChatClient 抽象（M3 任务 3.1.1）。
 *
 * <p>编排层与离线脚本调用大模型的唯一入口，屏蔽供应商差异：调用方只说"发起一次对话"，
 * 不感知 baseUrl、鉴权、模型名、超时重试与降级链等供应商细节。换供应商/换模型只改装配，
 * 调用方代码零改动。</p>
 *
 * <p>职责边界：本接口只承诺"返回模型输出的文本内容"（协议信封 choices[0].message.content
 * 已在传输层解析，调用方不接触协议结构），不做业务解析。输出契约（JSON Schema 校验）、
 * 解析失败重试、ID 回库校验由 {@link StructuredChatClient} 在其上叠加；
 * 传输层重试（429/5xx/网络抖动）与供应商降级由实现类承担，两层重试是独立维度。</p>
 */
public interface ChatClient {

    /**
     * 发起一次对话补全（多轮消息列表），返回模型输出结果。
     *
     * @param context 对话上下文（至少一条消息；多轮场景含 assistant 历史轮次）
     * @return 模型输出结果（含实际供应商/模型）
     * @throws com.tripmap.common.exception.ExternalApiException 外部调用失败：
     *         可重试错误（429/5xx/网络）耗尽后 retryable=true；
     *         密钥失效/响应非法等立即失败 retryable=false
     */
    ChatResponse chat(ChatContext context);

    /** 主供应商标识（降级链首候选），观测/日志用 */
    String supplier();

    /** 主模型名（降级链首候选），观测/日志用 */
    String model();

    /** 便捷入口：只取输出文本 */
    default String chatText(ChatContext context) {
        return chat(context).content();
    }

    /** 单轮便捷入口：system + user 两轮消息，只取输出文本 */
    default String chatText(String systemPrompt, String userMessage) {
        return chatText(ChatContext.of(systemPrompt, userMessage));
    }

    /**
     * 流式对话补全（M3 任务 3.10.4：攻略 token stream，供 SSE {@code token_stream} 使用）。
     *
     * <p>逐段回调 {@code onToken}（增量文本，调用方按到达顺序拼接即得全文），
     * 返回与 {@link #chat(ChatContext)} 同形状的全量聚合结果。流式只影响"怎么送达"，
     * 不改变契约：结构化输出仍走 {@link StructuredChatClient} 的非流式通道。</p>
     *
     * <p><b>默认实现退化为非流式</b>：一次 {@link #chat(ChatContext)} 后把完整文本
     * 作为单段回调。这样不支持 SSE 的供应商/装饰器不会让上层失败（前端仅失去
     * 打字机效果，仍能收到全文），实现类可按供应商能力覆写为真正的增量流。</p>
     *
     * @param context 对话上下文
     * @param onToken 增量文本回调（非空；实现类应保证回调发生在"收到即推"的时序上）
     * @return 聚合结果（内容与逐段回调拼接结果一致）
     */
    default ChatResponse chatStream(ChatContext context, Consumer<String> onToken) {
        ChatResponse response = chat(context);
        onToken.accept(response.content());
        return response;
    }
}
