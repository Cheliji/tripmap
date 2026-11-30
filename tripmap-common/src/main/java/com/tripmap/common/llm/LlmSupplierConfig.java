package com.tripmap.common.llm;

import lombok.Builder;
import lombok.Getter;

/**
 * 单个 LLM 供应商候选的完整配置（OpenAI 兼容协议）。
 *
 * <p>一个候选 = 供应商 + baseUrl + 模型 + 密钥 + 超时/重试/温度等传输参数。
 * 降级链（{@link FallbackChatClient}）由多个候选有序组成：同一供应商换模型、
 * 或切换供应商，都只是多放一个候选。</p>
 *
 * <p>含密钥字段，故用 {@code @Getter + @Builder} 而非 {@code @Data}——
 * 避免默认 toString 泄露 apiKey（AGENTS.md 第 6 节）。</p>
 */
@Getter
@Builder
public class LlmSupplierConfig {

    /** 供应商标识（日志与 ExternalApiException.supplier 展示用） */
    private final String supplier;

    /** API Key（环境变量注入，禁止硬编码/入库） */
    private final String apiKey;

    /** 供应商域名（OpenAI 兼容协议） */
    private final String baseUrl;

    /** 对话模型名 */
    private final String model;

    /** 连接超时（毫秒） */
    @Builder.Default
    private final int connectTimeoutMs = 3000;

    /** 读取超时（毫秒） */
    @Builder.Default
    private final int readTimeoutMs = 60000;

    /** 最大重试次数（指数退避，不含首次调用）。0 表示不重试 */
    @Builder.Default
    private final int maxRetries = 2;

    /** 重试退避基准间隔（毫秒）：第 n 次重试等待 base * 2^(n-1) + 抖动 */
    @Builder.Default
    private final long retryBaseDelayMs = 500;

    /** 采样温度（低温度保证结构化抽取稳定） */
    @Builder.Default
    private final double temperature = 0.2;

    /** 是否强制 JSON 输出（response_format=json_object，OpenAI 兼容协议） */
    @Builder.Default
    private final boolean jsonMode = true;
}
