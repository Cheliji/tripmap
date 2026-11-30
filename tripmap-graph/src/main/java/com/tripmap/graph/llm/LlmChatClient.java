package com.tripmap.graph.llm;

/**
 * 统一 ChatClient 抽象（M3 任务 3.1.1，设计说明书 §6.3「约束与校验」、§10 大模型选型）
 *
 * <p>编排层所有节点（意图校验/偏好解析/候选筛选/日内编排/攻略生成/评测……）调用大模型的
 * 唯一入口，屏蔽供应商差异：DeepSeek 与硅基流动均为 OpenAI 兼容协议，节点只说"发起一次
 * 对话"，不感知 baseUrl、鉴权、模型名、超时重试等供应商细节；换供应商只换适配实现，
 * 节点代码零改动。</p>
 *
 * <p>职责边界：本接口只承诺"返回模型输出的文本内容"，不做任何解析。输出契约
 * （JSON Schema 校验）、解析失败重试、ID 回库校验由 {@code StructuredChatClient}
 * （任务 3.1.2）在其上叠加；传输层重试（429/5xx/网络抖动）由底层客户端承担，
 * 两层重试是两个独立维度，互不混用计数。</p>
 */
public interface LlmChatClient {

    /**
     * 发起一次对话补全，返回模型输出文本。
     *
     * @param systemPrompt 系统提示词（角色设定、输出契约等）
     * @param userMessage  用户消息（业务输入素材）
     * @return 模型输出文本（内容形状由调用方与模型约定，本层不解析）
     * @throws com.tripmap.common.exception.ExternalApiException 外部调用失败：
     *         可重试错误（429/5xx/网络）耗尽后 retryable=true；
     *         密钥失效/响应非法等立即失败 retryable=false
     */
    String chat(String systemPrompt, String userMessage);
}
