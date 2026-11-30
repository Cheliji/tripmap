package com.tripmap.graph.llm;

import com.tripmap.common.llm.ChatMessage;
import com.tripmap.tool.deepseek.DeepSeekChatClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * DeepSeek 供应商适配（M3 任务 3.1.1，设计说明书 §10：候选 DeepSeek/硅基流动）
 *
 * <p>委托 tripmap-tool 的传输层薄客户端 {@link DeepSeekChatClient}——超时控制、
 * 指数退避重试（429/5xx/网络异常）、错误归一化（ExternalApiException 400004）、
 * 协议信封解析（choices[0].message.content 提取）均已在传输层实现，本类只做
 * 接口适配与调用观测埋点。切换/新增硅基流动时新增同构适配类即可
 * （同为 OpenAI 兼容协议，传输逻辑可直接复用）。</p>
 *
 * <p>零 Spring 注解：装配由 tripmap-server 统一负责（与 DeepSeekProperties 同款约定）。</p>
 */
public class DeepSeekLlmChatClient implements LlmChatClient {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekLlmChatClient.class);

    private final DeepSeekChatClient transport;

    public DeepSeekLlmChatClient(DeepSeekChatClient transport) {
        this.transport = transport;
    }

    @Override
    public String chat(List<ChatMessage> messages) {
        long startNanos = System.nanoTime();
        String content = transport.chatJson(messages);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        // 调用观测埋点：耗时供节点级 SLA 观测（任务 3.2.4）汇总，字符数粗估 token 量级
        int inputChars = messages.stream().mapToInt(m -> m.content().length()).sum();
        log.info("LLM 调用完成 supplier=DeepSeek 耗时={}ms 轮次={} 输入={}字符 输出={}字符",
                elapsedMs, messages.size(), inputChars, content.length());
        return content;
    }
}
