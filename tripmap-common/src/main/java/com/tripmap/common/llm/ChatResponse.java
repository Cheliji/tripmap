package com.tripmap.common.llm;

/**
 * 一次对话补全的结果封装。
 *
 * <p>除模型输出文本外，携带实际完成本次调用的供应商与模型名——
 * 降级链（{@link FallbackChatClient}）切换候选后，调用方与观测日志可据此定位
 * "最终是谁答的"，而非只能看到抽象入口。</p>
 *
 * @param content  模型输出文本（choices[0].message.content，协议信封已在传输层解析）
 * @param supplier 实际完成调用的供应商标识（如 DeepSeek / 硅基流动）
 * @param model    实际使用的模型名
 */
public record ChatResponse(String content, String supplier, String model) {
}
