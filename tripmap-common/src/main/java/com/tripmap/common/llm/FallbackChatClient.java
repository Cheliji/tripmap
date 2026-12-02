package com.tripmap.common.llm;

import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.result.ResultCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * LLM 降级链（M3 任务 3.1.1 降级能力）。
 *
 * <p>按顺序持有多个 {@link ChatClient} 候选（供应商或模型均可），某个候选调用失败
 * （抛 {@link ExternalApiException}）时自动切换到下一个候选，直到成功或全部耗尽。
 * 每个候选内部的传输层重试由其自身负责，本类只做"候选间"的降级切换，两级重试互不混用。</p>
 *
 * <p>全部耗尽时抛出最后一个候选的异常；单候选时退化为透传，无额外开销。</p>
 */
public class FallbackChatClient implements ChatClient {

    private static final Logger log = LoggerFactory.getLogger(FallbackChatClient.class);

    private final List<ChatClient> delegates;

    public FallbackChatClient(List<ChatClient> delegates) {
        if (delegates == null || delegates.isEmpty()) {
            throw new IllegalArgumentException("降级链至少需要一个候选 ChatClient");
        }
        this.delegates = List.copyOf(delegates);
    }

    @Override
    public ChatResponse chat(ChatContext context) {
        ExternalApiException lastFailure = null;
        for (int i = 0; i < delegates.size(); i++) {
            ChatClient candidate = delegates.get(i);
            try {
                ChatResponse response = candidate.chat(context);
                if (i > 0) {
                    log.info("LLM 降级生效：前 {} 个候选失败，最终由 supplier={} model={} 完成",
                            i, response.supplier(), response.model());
                }
                return response;
            } catch (ExternalApiException e) {
                lastFailure = e;
                log.warn("LLM 候选 {}/{} supplier={} 调用失败，切换下一个候选：{}",
                        i + 1, delegates.size(), candidate.supplier(), e.getMessage());
            }
        }
        throw lastFailure != null ? lastFailure
                : new ExternalApiException(ResultCode.EXTERNAL_LLM, "LLM", true);
    }

    @Override
    public String supplier() {
        return delegates.get(0).supplier();
    }

    @Override
    public String model() {
        return delegates.get(0).model();
    }

    /**
     * 流式降级：与 {@link #chat(ChatContext)} 同口径，但多一条硬约束——
     * <b>仅当本轮尚未向调用方推送任何增量时才能切换候选</b>。已经推出去的 token
     * 无法撤回重放，此时直接抛出（上层可整体重生成，SSE 层用重生成信号清屏）。
     */
    @Override
    public ChatResponse chatStream(ChatContext context, Consumer<String> onToken) {
        ExternalApiException lastFailure = null;
        for (int i = 0; i < delegates.size(); i++) {
            ChatClient candidate = delegates.get(i);
            AtomicInteger emitted = new AtomicInteger();
            Consumer<String> counting = delta -> {
                emitted.incrementAndGet();
                onToken.accept(delta);
            };
            try {
                ChatResponse response = candidate.chatStream(context, counting);
                if (i > 0) {
                    log.info("LLM 流式降级生效：前 {} 个候选失败，最终由 supplier={} model={} 完成",
                            i, response.supplier(), response.model());
                }
                return response;
            } catch (ExternalApiException e) {
                lastFailure = e;
                if (emitted.get() > 0) {
                    log.warn("LLM 候选 {}/{} supplier={} 已推送 {} 段增量后失败，无法回退重播，直接抛出：{}",
                            i + 1, delegates.size(), candidate.supplier(), emitted.get(), e.getMessage());
                    throw e;
                }
                log.warn("LLM 流式候选 {}/{} supplier={} 调用失败（尚未推送增量），切换下一个候选：{}",
                        i + 1, delegates.size(), candidate.supplier(), e.getMessage());
            }
        }
        throw lastFailure != null ? lastFailure
                : new ExternalApiException(ResultCode.EXTERNAL_LLM, "LLM", true);
    }
}
