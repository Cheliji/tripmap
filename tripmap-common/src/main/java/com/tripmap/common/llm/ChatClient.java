package com.tripmap.common.llm;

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
}
