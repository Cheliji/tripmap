package com.tripmap.server.config;

import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.FallbackChatClient;
import com.tripmap.common.llm.LlmProperties;
import com.tripmap.common.llm.LlmSupplierConfig;
import com.tripmap.common.llm.OpenAiCompatibleChatClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * LLM 统一 ChatClient 装配（M3 任务 3.1.1）。
 *
 * <p>按 {@code tripmap.llm.fallback-order} 顺序构建降级链：前一个供应商/模型失败自动
 * 切换下一个（换供应商或换模型均只是调整候选）。供应商缺 api-key 或 model 时自动从
 * 降级链跳过；全部缺失则启动即失败（fail-fast，与 AmapClient 同款约定）。</p>
 *
 * <p>运行时统一装配在 tripmap-server；tripmap-poi 离线脚本不走 Spring，由 EnrichMain
 * 自行 new（同样复用 tripmap-common 的 ChatClient）。</p>
 */
@Configuration
public class LlmConfig {

    private static final Logger log = LoggerFactory.getLogger(LlmConfig.class);

    @Bean
    @ConfigurationProperties("tripmap.llm")
    public LlmProperties llmProperties() {
        return new LlmProperties();
    }

    @Bean
    public ChatClient llmChatClient(LlmProperties properties) {
        List<ChatClient> candidates = new ArrayList<>();
        for (String name : properties.getFallbackOrder()) {
            LlmProperties.Provider provider = properties.getProviders().get(name);
            if (provider == null) {
                log.warn("LLM 供应商 {} 无配置，已从降级链跳过", name);
                continue;
            }
            if (!StringUtils.hasText(provider.getApiKey())) {
                log.warn("LLM 供应商 {} 未配置 api-key，已从降级链跳过（缺密钥自动降级）", name);
                continue;
            }
            if (!StringUtils.hasText(provider.getModel())) {
                log.warn("LLM 供应商 {} 未配置 model，已从降级链跳过", name);
                continue;
            }
            LlmSupplierConfig config = LlmSupplierConfig.builder()
                    .supplier(StringUtils.hasText(provider.getSupplier()) ? provider.getSupplier() : name)
                    .apiKey(provider.getApiKey())
                    .baseUrl(StringUtils.hasText(provider.getBaseUrl()) ? provider.getBaseUrl() : defaultBaseUrl(name))
                    .model(provider.getModel())
                    .connectTimeoutMs(properties.getConnectTimeoutMs())
                    .readTimeoutMs(properties.getReadTimeoutMs())
                    .maxRetries(properties.getMaxRetries())
                    .retryBaseDelayMs(properties.getRetryBaseDelayMs())
                    .temperature(properties.getTemperature())
                    .jsonMode(properties.isJsonMode())
                    .build();
            candidates.add(new OpenAiCompatibleChatClient(config));
        }
        if (candidates.isEmpty()) {
            throw new IllegalStateException(
                    "未配置任何可用 LLM 供应商：请设置 LLM 相关环境变量（禁止硬编码/入库，AGENTS.md 第 5 节）");
        }
        log.info("LLM 统一 ChatClient 装配完成，降级链: {}",
                candidates.stream().map(c -> c.supplier() + "(" + c.model() + ")").toList());
        return new FallbackChatClient(candidates);
    }

    private static String defaultBaseUrl(String name) {
        if ("deepseek".equals(name)) {
            return "https://api.deepseek.com";
        }
        if ("siliconflow".equals(name)) {
            return "https://api.siliconflow.cn";
        }
        return null;
    }
}
