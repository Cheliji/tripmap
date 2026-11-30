package com.tripmap.graph.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.result.ResultCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 统一结构化输出封装（M3 任务 3.1.2，设计说明书 §6.3「约束与校验」）
 *
 * <p>在 {@link LlmChatClient} 之上叠加"让模型输出变成可信 Java 对象"的全过程：</p>
 * <ol>
 *   <li><b>JSON Schema 约束</b>：Schema 同源两用——注入 prompt 收窄模型自由度（请求侧），
 *       本地校验器机器裁决（解析侧）。本地校验是最终裁决：传输层的
 *       {@code response_format=json_object} 只保证"是合法 JSON"，不保证字段齐全/
 *       类型正确/枚举合法；</li>
 *   <li><b>解析失败重试</b>：非法 JSON / Schema 违规 / 反序列化失败，均把"具体哪错了"
 *       以对话轮次回填（assistant 错误输出 + user 修正要求），模型对照自己说错的话
 *       自我修正（局部修复，不整轮重跑，AGENTS.md 第 1 节），最多重试
 *       {@code spec.maxRetries} 次。与传输层重试（429/5xx）是两个独立维度，
 *       互不混用计数；</li>
 *   <li><b>ID 回库校验</b>：清单外 ID（幻觉引用）视为校验失败，同样走反馈重试；
 *       重试耗尽即拒绝——幻觉事实绝不放行下游。</li>
 * </ol>
 *
 * <p>职责边界：本类只保证"形状正确、引用合法"，不判断内容合理性
 * （那是 M5 评测双保险的职责，不在此处越界）。</p>
 */
public class StructuredChatClient {

    private static final Logger log = LoggerFactory.getLogger(StructuredChatClient.class);

    /** 本层不感知具体供应商（由 LlmChatClient 适配决定），日志/异常中供应商统一记为 LLM */
    private static final String SUPPLIER = "LLM";

    private final LlmChatClient chatClient;
    private final ObjectMapper objectMapper;
    private final JsonSchemaFactory schemaFactory;

    public StructuredChatClient(LlmChatClient chatClient) {
        this(chatClient, new ObjectMapper());
    }

    public StructuredChatClient(LlmChatClient chatClient, ObjectMapper objectMapper) {
        this.chatClient = chatClient;
        this.objectMapper = objectMapper;
        this.schemaFactory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    }

    /**
     * 发起一次结构化对话：Schema 注入 prompt → 调用 → 解析 → 机器校验 → ID 回库校验，
     * 任一环节失败则带错误反馈重试，耗尽后抛外部服务异常。
     *
     * @param systemPrompt 系统提示词（角色设定、业务规则；输出契约由本方法自动追加）
     * @param userMessage  用户消息（业务输入素材，如候选清单、背景摘要）
     * @param spec         输出契约（Schema + 目标类型 + 可选 ID 白名单）
     * @return 校验通过的结构化结果（形状正确、ID 引用全部合法）
     * @throws ExternalApiException 重试耗尽仍不合格（retryable=false）；
     *                              传输层失败按传输层口径原样抛出
     * @throws IllegalStateException Schema 本身非法（开发期 bug，与模型无关，快速失败）
     */
    public <T> T chatStructured(String systemPrompt, String userMessage, StructuredOutputSpec<T> spec) {
        JsonSchema schema = compileSchema(spec.getJsonSchema());
        String contractPrompt = systemPrompt
                + "\n\n【输出契约】你的回复有且仅有一个 JSON 对象，不要输出任何解释文字或 Markdown 代码围栏，"
                + "严格遵守以下 JSON Schema：\n" + spec.getJsonSchema();

        // 对话历史随重试增长：assistant 错误轮 + user 修正轮依次回填，模型对照自己的错误自我修正
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(contractPrompt));
        messages.add(ChatMessage.user(userMessage));

        String feedback = null;
        int maxAttempts = spec.getMaxRetries() + 1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String raw = chatClient.chat(List.copyOf(messages));
            try {
                T value = parseValidateAndCheck(raw, schema, spec);
                if (attempt > 1) {
                    log.info("LLM 结构化输出经 {} 次自我修正后通过校验", attempt - 1);
                }
                return value;
            } catch (OutputRejectedException e) {
                log.warn("LLM 结构化输出第 {}/{} 次未通过校验：{}", attempt, maxAttempts, e.getMessage());
                feedback = e.getMessage();
                messages.add(ChatMessage.assistant(raw));
                messages.add(ChatMessage.user("【修正要求】你上一次的输出未通过校验，请逐项修正后重新输出：\n" + feedback));
            }
        }
        log.error("LLM 结构化输出连续 {} 次未通过校验，拒绝放行。最后原因：{}", maxAttempts, feedback);
        throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                "LLM 结构化输出连续 " + maxAttempts + " 次未通过校验", SUPPLIER, false);
    }

    /** 解析 → Schema 机器裁决 → 反序列化 → ID 回库校验；任一失败抛 OutputRejectedException 携带可反馈原因 */
    private <T> T parseValidateAndCheck(String raw, JsonSchema schema, StructuredOutputSpec<T> spec) {
        JsonNode node = parseJson(raw);

        Set<ValidationMessage> violations = schema.validate(node);
        if (!violations.isEmpty()) {
            throw new OutputRejectedException("JSON Schema 校验失败：\n" + violations.stream()
                    .map(v -> "- " + v.getMessage())
                    .collect(Collectors.joining("\n")));
        }

        final T value;
        try {
            value = objectMapper.treeToValue(node, spec.getType());
        } catch (JsonProcessingException e) {
            throw new OutputRejectedException(
                    "JSON 反序列化为 " + spec.getType().getSimpleName() + " 失败：" + e.getOriginalMessage());
        }

        if (spec.getIdExtractor() != null && spec.getIdWhitelist() != null) {
            List<String> offenders = IdWhitelistValidator.findOffenders(
                    spec.getIdExtractor().apply(value), spec.getIdWhitelist());
            if (!offenders.isEmpty()) {
                throw new OutputRejectedException("以下 ID 不在候选清单内（清单外 ID 直接拒绝）："
                        + String.join("、", offenders) + "。只允许使用输入材料中给出的 ID。");
            }
        }
        return value;
    }

    private JsonNode parseJson(String raw) {
        String stripped = stripCodeFence(raw);
        try {
            return objectMapper.readTree(stripped);
        } catch (Exception e) {
            throw new OutputRejectedException("输出不是合法 JSON：" + e.getMessage());
        }
    }

    /** 剥离模型常见的 Markdown 代码围栏（```json ... ```）；契约已禁止但模型偶发违规，此处兼容 */
    private static String stripCodeFence(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline > 0) {
                s = s.substring(firstNewline + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
            s = s.trim();
        }
        return s;
    }

    private JsonSchema compileSchema(String schemaText) {
        try {
            return schemaFactory.getSchema(schemaText);
        } catch (Exception e) {
            // Schema 非法属开发期 bug（节点声明错了合同），与模型无关，快速失败不进重试
            throw new IllegalStateException("JSON Schema 非法（开发期错误，非模型问题）：" + e.getMessage(), e);
        }
    }

    /** 结构化输出被拒绝（内部控制流信号，消息即反馈给模型的修正依据，不外抛） */
    private static final class OutputRejectedException extends RuntimeException {
        private OutputRejectedException(String message) {
            super(message);
        }
    }
}
