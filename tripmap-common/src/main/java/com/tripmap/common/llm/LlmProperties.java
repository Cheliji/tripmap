package com.tripmap.common.llm;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一 ChatClient 装配配置（纯 POJO，零 Spring 注解，运行时由 tripmap-server 绑定）。
 *
 * <p>降级链 = {@code fallback-order} 指定顺序 + {@code providers} 各供应商配置：
 * 前一个供应商/模型失败自动切换下一个。api-key 一律环境变量注入，禁止硬编码/入库。</p>
 *
 * <p>时间/重试/温度等传输参数为降级链全局共用；单个候选仅区分供应商、baseUrl、模型、密钥。</p>
 */
@Getter
@Setter
public class LlmProperties {

    /** 降级顺序（供应商 id 列表）：前一个失败自动切换下一个 */
    private List<String> fallbackOrder = new ArrayList<>(List.of("deepseek", "siliconflow"));

    /** 是否强制 JSON 输出（结构化封装与 POI 整理均依赖） */
    private boolean jsonMode = true;

    /** 采样温度（低温度保证结构化抽取稳定） */
    private double temperature = 0.2;

    /** 连接超时（毫秒） */
    private int connectTimeoutMs = 3000;

    /** 读取超时（毫秒） */
    private int readTimeoutMs = 60000;

    /** 最大重试次数（指数退避，不含首次调用）。0 表示不重试 */
    private int maxRetries = 2;

    /** 重试退避基准间隔（毫秒） */
    private long retryBaseDelayMs = 500;

    /** 各供应商配置，key 为 fallback-order 引用的供应商 id */
    private Map<String, Provider> providers = new LinkedHashMap<>();

    /** 单个供应商配置 */
    @Getter
    @Setter
    public static class Provider {

        /** 供应商标识（日志展示用，缺省回退到 map key） */
        private String supplier;

        /** API Key（环境变量注入，禁止硬编码/入库） */
        private String apiKey;

        /** 供应商域名（OpenAI 兼容协议） */
        private String baseUrl;

        /** 对话模型名 */
        private String model;
    }
}
