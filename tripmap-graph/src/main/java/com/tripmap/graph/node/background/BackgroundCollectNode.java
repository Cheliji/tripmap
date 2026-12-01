package com.tripmap.graph.node.background;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.common.llm.StructuredOutputSpec;
import com.tripmap.graph.llm.PromptKeys;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.node.intent.IntentCheckConfig;
import com.tripmap.graph.state.BackgroundField;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.StateKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 背景收集节点（任务 3.4.1 / 3.4.2，设计说明书 §5 流程 D 与 §12）。
 *
 * <p><b>分工</b>：LLM 只做「本轮文本 → 背景字段增量 + 一句自然语言追问」（prompt 与 Schema
 * 统一来自 prompts.md，{@link PromptKeys#BACKGROUND_EXTRACT}）；<b>合并、合法性校验、
 * 缺什么、走哪条边，全部由代码决定</b>（{@link BackgroundMerger} / {@link BackgroundRules}）。</p>
 *
 * <p><b>本轮文本来源</b>：{@link StateKeys#USER_ANSWER} 非空时视为多轮补全的回答（优先）；
 * 否则取 {@link StateKeys#USER_INPUT} 首轮自由文本。回答消费后置空串（引擎禁止 null）。</p>
 *
 * <p><b>输出</b>：{@link StateKeys#BACKGROUND}（合并后全量）、
 * {@link StateKeys#BACKGROUND_REPLY}（自然语言追问，完备时清空）、
 * {@link StateKeys#NEXT_NODE}（完备 → {@link #NEXT_CANDIDATES}；仍缺 → {@link #NEXT_SELF} 继续问）。</p>
 *
 * <p><b>中断/恢复</b>（3.4.3 / 3.4.4，2026-12-01 决定延后到全部节点实现完成后）：本节点只做
 * 单轮纯函数，"问 → 用户答 → 再问"的图级中断由后续任务在
 * {@code collect_background → await_answer(interruptBefore) → collect_background} 回边上落地，
 * 节点契约不变；节点级多轮合并已由 {@code BackgroundCollectNodeTest} 覆盖。</p>
 */
public class BackgroundCollectNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(BackgroundCollectNode.class);

    /** 仍缺信息时留在本节点（图装配后对应"中断等用户回答"） */
    public static final String NEXT_SELF = "collect_background";

    /** 背景完备后的去向：候选筛选节点（3.5 落地，图装配时注册同名节点） */
    public static final String NEXT_CANDIDATES = "filter_candidates";

    private final StructuredChatClient structuredChatClient;
    private final PromptStore promptStore;
    private final IntentCheckConfig cityConfig;
    private final Clock clock;

    public BackgroundCollectNode(StructuredChatClient structuredChatClient,
                                 PromptStore promptStore,
                                 IntentCheckConfig cityConfig) {
        this(structuredChatClient, promptStore, cityConfig, Clock.systemDefaultZone());
    }

    /** 单测注入固定时钟，保证"日期已过"类判定可复现 */
    public BackgroundCollectNode(StructuredChatClient structuredChatClient,
                                 PromptStore promptStore,
                                 IntentCheckConfig cityConfig,
                                 Clock clock) {
        this.structuredChatClient = structuredChatClient;
        this.promptStore = promptStore;
        this.cityConfig = cityConfig;
        this.clock = clock;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        LocalDate today = LocalDate.now(clock);
        BackgroundSchema existing = readBackground(state);
        String answer = state.value(StateKeys.USER_ANSWER, String.class).orElse("").trim();
        String input = state.value(StateKeys.USER_INPUT, String.class).orElse("").trim();
        String roundText = answer.isEmpty() ? input : answer;
        String source = answer.isEmpty() ? "user_input/首轮" : "user_answer/补全轮";
        log.info("背景收集开始：来源={}，文本={}，已收集={}", source, abbreviate(roundText), describe(existing));

        // ① 无文本可抽（如客户端空提交）：不调 LLM，按代码口径直接追问缺失项
        if (roundText.isEmpty()) {
            return askByTemplate(existing, today, "本轮无文本输入");
        }

        // ② LLM 一次调用：字段增量 + 自然语言追问
        BackgroundExtraction extraction = structuredChatClient.chatStructured(
                buildSystemPrompt(today, existing), roundText, spec());
        log.info("LLM 抽取：成人={}，儿童={}，老人={}，日期={}~{}，城市={}，预算={}，偏好={}，必去={}，追问={}",
                extraction.getAdults(), extraction.getChildren(), extraction.getElders(),
                extraction.getStartDate(), extraction.getEndDate(), extraction.getCity(), extraction.getBudget(),
                extraction.getPreferences(), extraction.getMustVisitSpots(), abbreviate(extraction.getQuestion()));

        // ③ 代码合并 + 校验（非空覆盖、null 沿用、非法丢弃并记原因）
        BackgroundMerger.MergeResult merged = BackgroundMerger.merge(existing, extraction, today, cityConfig);
        BackgroundSchema background = merged.background();
        List<BackgroundField> missing = BackgroundRules.missingRequired(background, today);
        boolean complete = missing.isEmpty() && merged.notes().isEmpty();

        // ④ 追问文案：代码校验说明 + LLM 自然语言追问（缺省用模板兜底）；完备时清空防残留
        String reply = complete ? "" : BackgroundReplies.compose(extraction.getQuestion(), missing, merged.notes());
        return update(background, reply, complete, missing, merged.notes());
    }

    // ===================== 内部实现 =====================

    /** 空输入短路：不消耗 LLM 调用，直接按模板追问缺失项 */
    private Map<String, Object> askByTemplate(BackgroundSchema existing, LocalDate today, String reason) {
        BackgroundSchema background = existing == null ? new BackgroundSchema() : existing;
        List<BackgroundField> missing = BackgroundRules.missingRequired(background, today);
        log.info("{}，短路不调 LLM：missing={}", reason, missing);
        boolean complete = missing.isEmpty();
        String reply = complete ? "" : BackgroundReplies.ask(missing);
        return update(background, reply, complete, missing, List.of());
    }

    private Map<String, Object> update(BackgroundSchema background, String reply, boolean complete,
                                       List<BackgroundField> missing, List<String> notes) {
        String next = complete ? NEXT_CANDIDATES : NEXT_SELF;
        log.info("背景收集结束：missing={}，丢弃说明={}，next_node={}，background_reply={}",
                missing, notes, next, abbreviate(reply));

        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.BACKGROUND, background);
        update.put(StateKeys.BACKGROUND_REPLY, reply);
        update.put(StateKeys.NEXT_NODE, next);
        // 本轮回答已消费，置空串（引擎禁止 null 值）
        update.put(StateKeys.USER_ANSWER, "");
        return update;
    }

    /** system prompt：注入今天日期、支持城市与已收集背景（改城市/改口径不改 prompt 文件） */
    private String buildSystemPrompt(LocalDate today, BackgroundSchema existing) {
        return promptStore.get(PromptKeys.BACKGROUND_EXTRACT, Map.of(
                "today", today + "（" + weekdayCn(today) + "）",
                "supportedCities", String.join("、", cityConfig.getSupportedCities()),
                "existingBackground", describe(existing)));
    }

    /** 输出契约：Schema 与 prompt 同源存放于 prompts.md；本节点不引用事实 ID，无需 ID 白名单 */
    private StructuredOutputSpec<BackgroundExtraction> spec() {
        return StructuredOutputSpec.<BackgroundExtraction>builder()
                .jsonSchema(promptStore.get(PromptKeys.BACKGROUND_EXTRACT_SCHEMA))
                .type(BackgroundExtraction.class)
                .build();
    }

    /** 读已收集背景：兼容引擎按 Jackson 反序列化后可能给出的 Map 形态（Map 形态在 3.4.3 落地时统一处理） */
    private BackgroundSchema readBackground(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.BACKGROUND);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof BackgroundSchema background) {
            return background;
        }
        log.warn("background 非 BackgroundSchema 形态（{}），按未收集处理", value.getClass().getName());
        return null;
    }

    /** 已收集背景的中文可读描述（注入 prompt 与日志，避免把内部结构直接抛给模型） */
    private static String describe(BackgroundSchema background) {
        if (background == null) {
            return "空（尚未收集）";
        }
        return "人员[成人=" + nz(background.getAdults())
                + "，儿童=" + nz(background.getChildren())
                + "，老人=" + nz(background.getElders()) + "]"
                + "，日期[" + background.getStartDate() + "~" + background.getEndDate() + "]"
                + "，目的地[" + background.getCity() + "]"
                + "，预算[" + background.getBudget() + "]"
                + "，偏好" + nullSafe(background.getPreferences())
                + "，必去" + nullSafe(background.getMustVisitSpots());
    }

    private static String nullSafe(List<String> values) {
        return values == null || values.isEmpty() ? "[]" : values.toString();
    }

    private static String weekdayCn(LocalDate date) {
        DayOfWeek dayOfWeek = date.getDayOfWeek();
        return switch (dayOfWeek) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "<null>";
        }
        return text.length() <= 80 ? text : text.substring(0, 80) + "…";
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }
}
