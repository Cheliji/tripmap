package com.tripmap.graph.node.intent;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.common.llm.StructuredOutputSpec;
import com.tripmap.graph.llm.PromptKeys;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.StateKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

/**
 * 意图校验节点（任务 3.3，设计说明书 §5「意图校验分类（v1.6 细化）」）。
 *
 * <p>分工原则：<b>LLM 只做语义理解，代码做全部裁决</b>——</p>
 * <ol>
 *   <li>可选短路：输入显式命中知名非白名单城市且未提及支持城市 → 直接拒绝，省一次 LLM 调用；</li>
 *   <li>LLM 一次调用输出结构化 verdict（六类意图 + 抽取城市 + 理由），prompt 与 Schema
 *       统一来自 prompts.md（{@link PromptKeys#INTENT_CLASSIFY}）；</li>
 *   <li>代码裁决：白名单比对与路由映射全部在代码执行——LLM 判 PLAN_SUPPORTED 但城市
 *       不在白名单 → 改判 CITY_UNSUPPORTED；LLM 误判 CITY_UNSUPPORTED 但城市其实在
 *       白名单 → 改判放行。两个方向的误判都由代码兜底；</li>
 *   <li>分流回复：五类拒绝/自述场景写 {@link StateKeys#INTENT_REPLY} 并路由 END；
 *       通过时清空回复（同 threadId 复跑不残留）并路由背景收集节点。</li>
 * </ol>
 */
public class IntentCheckNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(IntentCheckNode.class);

    /** 通过后去向：背景收集节点（3.4 落地，图装配时注册同名节点） */
    public static final String NEXT_COLLECT_BACKGROUND = "collect_background";

    private final StructuredChatClient structuredChatClient;
    private final PromptStore promptStore;
    private final IntentCheckConfig config;

    public IntentCheckNode(StructuredChatClient structuredChatClient,
                           PromptStore promptStore,
                           IntentCheckConfig config) {
        this.structuredChatClient = structuredChatClient;
        this.promptStore = promptStore;
        this.config = config;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        String input = state.value(StateKeys.USER_INPUT, String.class).orElse("").trim();
        log.info("意图校验开始，user_input={}", abbreviate(input));

        if (input.isEmpty()) {
            return reject(IntentType.IRRELEVANT, IntentReplies.IRRELEVANT, "空输入");
        }

        // ① 可选短路：显式命中非白名单知名城市（省 LLM 调用，不承担识别准确率）
        String hit = config.shortCircuitHit(input);
        if (hit != null) {
            return reject(IntentType.CITY_UNSUPPORTED, IntentReplies.cityUnsupported(hit),
                    "关键词短路命中非白名单城市：" + hit);
        }

        // ② LLM 一次调用：六类分类 + 城市抽取（prompt/Schema 统一来自 prompts.md）
        IntentVerdict verdict = structuredChatClient.chatStructured(buildSystemPrompt(), input, spec());
        IntentType llmIntent = IntentType.valueOf(verdict.getIntent().trim());
        log.info("LLM verdict：intent={}，city={}，reason={}", llmIntent, verdict.getCity(), verdict.getReason());

        // ③ 代码裁决：白名单为最终权威（LLM 两个方向的误判都兜底）
        IntentType finalIntent = adjudicate(llmIntent, verdict.getCity());

        // ④ 分流：通过 → 背景收集；其余 → 静态文案 + END
        return switch (finalIntent) {
            case PLAN_SUPPORTED -> {
                log.info("意图校验通过，路由 → {}", NEXT_COLLECT_BACKGROUND);
                yield pass();
            }
            case CITY_UNSUPPORTED -> reject(finalIntent, IntentReplies.cityUnsupported(verdict.getCity()),
                    "白名单裁决不通过，city=" + verdict.getCity());
            case MODIFY_PLAN -> reject(finalIntent, IntentReplies.MODIFY_PLAN, "修改行程模块预留");
            case SYSTEM_META -> reject(finalIntent, IntentReplies.SYSTEM_META, "系统自述");
            case TRAVEL_QA -> reject(finalIntent, IntentReplies.TRAVEL_QA, "旅游问答拒识+引导");
            case IRRELEVANT -> reject(finalIntent, IntentReplies.IRRELEVANT, "无关输入");
        };
    }

    /**
     * 代码裁决：规划类意图（PLAN_SUPPORTED / CITY_UNSUPPORTED）经白名单重判，可能双向改判；
     * 其余意图原样采纳（LLM 分类结果）。
     *
     * <p>城市为空时：PLAN_SUPPORTED 放行（MVP 仅杭州一城，目的地由背景收集节点必填确认兜底）；
     * CITY_UNSUPPORTED 维持拒绝（LLM 已判定非支持城市但抽不出名，如"帮我规划月球旅行"）。</p>
     */
    private IntentType adjudicate(IntentType llmIntent, String city) {
        if (llmIntent != IntentType.PLAN_SUPPORTED && llmIntent != IntentType.CITY_UNSUPPORTED) {
            return llmIntent;
        }
        if (city == null || city.isBlank()) {
            return llmIntent == IntentType.PLAN_SUPPORTED ? IntentType.PLAN_SUPPORTED : IntentType.CITY_UNSUPPORTED;
        }
        IntentType adjudicated = config.isSupported(city) ? IntentType.PLAN_SUPPORTED : IntentType.CITY_UNSUPPORTED;
        if (adjudicated != llmIntent) {
            log.warn("代码改判：LLM 判 {}，白名单裁决为 {}（city={}）", llmIntent, adjudicated, city);
        }
        return adjudicated;
    }

    /** system prompt：{supportedCities} 占位符注入白名单（配置化，改城市不改 prompt 文件） */
    private String buildSystemPrompt() {
        return promptStore.get(PromptKeys.INTENT_CLASSIFY,
                Map.of("supportedCities", String.join("、", config.getSupportedCities())));
    }

    /** 输出契约：Schema 与 prompt 同源存放于 prompts.md，无 ID 白名单（本节点不引用事实 ID） */
    private StructuredOutputSpec<IntentVerdict> spec() {
        return StructuredOutputSpec.<IntentVerdict>builder()
                .jsonSchema(promptStore.get(PromptKeys.INTENT_CLASSIFY_SCHEMA))
                .type(IntentVerdict.class)
                .maxRetries(2)
                .build();
    }

    /** 通过：清空历史回复（同 threadId 复跑不残留）并路由背景收集节点 */
    private Map<String, Object> pass() {
        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.INTENT_REPLY, "");
        update.put(StateKeys.NEXT_NODE, NEXT_COLLECT_BACKGROUND);
        return update;
    }

    /** 拒绝/自述：写分流回复并路由 END（回复经 State 透出给调用方） */
    private Map<String, Object> reject(IntentType intent, String reply, String cause) {
        log.info("意图校验分流：intent={}，原因={}，路由 → END", intent, cause);
        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.INTENT_REPLY, reply);
        update.put(StateKeys.NEXT_NODE, StateGraph.END);
        return update;
    }

    private static String abbreviate(String s) {
        return s.length() <= 50 ? s : s.substring(0, 50) + "...";
    }
}
