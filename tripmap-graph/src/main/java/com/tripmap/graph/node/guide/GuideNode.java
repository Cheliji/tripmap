package com.tripmap.graph.node.guide;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.llm.PromptKeys;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.graph.util.Weekdays;
import com.tripmap.tool.search.util.UncitedFactSentenceFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 攻略生成节点（任务 3.10，设计说明书 §5「攻略生成」/§14 风险应对）。
 *
 * <p><b>职责边界：只叙述、不改序</b>（与日期编排「只做日期编排」同款约束）。输入是
 * 已定时间线 + 用户背景 + 逐日天气 + 带来源的联网素材，产出一篇可读攻略。
 * 景点顺序由代码事后核对，模型"承诺不改序"不算数。</p>
 *
 * <p><b>流程</b>：</p>
 * <ol>
 *   <li>采集事实素材（3.10.1/3.10.2）：{@link GuideMaterialCollector} 调联网搜索（强制带来源）
 *       与天气工具；素材为空/远期日期 → 显式降级文案，禁止编造（AGENTS.md 原则 2）；</li>
 *   <li>流式生成（3.10.4）：{@link ChatClient#chatStream} 逐段推给 {@link GuideTokenSink}
 *       （SSE {@code token_stream}），同时聚合全文；</li>
 *   <li>分节解析 → 「无来源事实句删除」（{@code UncitedFactSentenceFilter}，TASKS 2.7.2）→
 *       输出后校验（3.10.3）：三个二级节齐全、逐日小节与时间线一一对应、每天景点首次出现
 *       顺序与计划一致；不合格<b>整段重生成</b>（≤{@value #DEFAULT_MAX_REGENERATE} 次，配置可覆写），
 *       重生成前经 {@link GuideTokenSink#onRestart} 通知前端清屏；</li>
 *   <li>敏感事项（预约/禁忌/限流等）自动追加「出行前二次核实」提示（3.10.2，无事实断言故不需引用）；</li>
 *   <li>写 {@link StateKeys#GUIDE}，路由 → {@link #NEXT_EVAL}（3.11 评测节点）。</li>
 * </ol>
 *
 * <p><b>流式与并发</b>：节点不感知 SSE 连接，只把增量交给注入的 {@link GuideTokenSink}；
 * 会话隔离由接收端实现承担（图装配 3.12 / SSE 接入 4.2 按 threadId 路由），
 * 单测注入收集型实现即可断言逐段推送。</p>
 *
 * <p>重生成耗尽仍不合格 → 抛 400004，不降级（与 3.7/3.8 同口径：LLM 不可用则整体不可用）。</p>
 */
public class GuideNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(GuideNode.class);

    /** 成功后的去向：评测节点（3.11 落地，图装配时注册同名节点） */
    public static final String NEXT_EVAL = "eval";

    /** 顺序校验不合格的重生成次数默认值（TASKS 3.10.3：≤2 次；实际取 {@link GuideConfig#getMaxRegenerate()}） */
    static final int DEFAULT_MAX_REGENERATE = 2;

    private final ChatClient chatClient;
    private final PromptStore promptStore;
    private final GuideMaterialCollector materialCollector;
    private final GuideConfig config;
    private final GuideTokenSink tokenSink;

    public GuideNode(ChatClient chatClient, PromptStore promptStore,
                     GuideMaterialCollector materialCollector, GuideConfig config) {
        this(chatClient, promptStore, materialCollector, config, GuideTokenSink.NOOP);
    }

    public GuideNode(ChatClient chatClient, PromptStore promptStore,
                     GuideMaterialCollector materialCollector, GuideConfig config,
                     GuideTokenSink tokenSink) {
        this.chatClient = chatClient;
        this.promptStore = promptStore;
        this.materialCollector = materialCollector;
        this.config = config;
        this.tokenSink = tokenSink == null ? GuideTokenSink.NOOP : tokenSink;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        BackgroundSchema background = readBackground(state);
        ItineraryTimeline timeline = readTimeline(state);
        // 本节点只会在时间线装配成功后运行，前置缺失属图装配错误，快速失败（不进对话环节）
        if (background == null || background.getCity() == null
                || timeline == null || timeline.getDays() == null || timeline.getDays().isEmpty()) {
            throw new IllegalStateException("攻略生成前置条件不满足：背景/时间线缺失（应由上游节点保证，属图装配错误）");
        }
        GuideMaterialCollector.Material material = materialCollector.collect(background, timeline);
        String system = promptStore.get(PromptKeys.GUIDE_WRITE);
        String baseMessage = buildUserMessage(background, timeline, material);
        log.info("攻略生成开始：{} 天，来源 {} 条，素材降级={}，远期天气={}，流式接收端={}",
                timeline.getDays().size(), material.sources().size(), material.degraded(),
                material.farWeather(), tokenSink.getClass().getSimpleName());

        String feedback = null;
        int maxAttempts = 1 + config.getMaxRegenerate();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String message = feedback == null ? baseMessage
                    : baseMessage + "\n\n【修正要求】你上一次的输出存在以下问题，请逐项修正后重新输出：\n" + feedback;
            long start = System.currentTimeMillis();
            ChatResponse response = chatClient.chatStream(ChatContext.of(system, message), tokenSink::onToken);
            log.info("攻略初稿就绪：第 {}/{} 次，输出 {} 字符，耗时 {}ms",
                    attempt, maxAttempts, response.content().length(), System.currentTimeMillis() - start);

            FilterOutcome filtered = filterUncitedFacts(GuideTextParser.parse(response.content()), material);
            List<String> problems = GuideOrderValidator.validate(filtered.parsed(), timeline);
            if (problems.isEmpty()) {
                GuideContent content = assemble(timeline, filtered, material);
                printGuide(content);
                Map<String, Object> update = new HashMap<>();
                update.put(StateKeys.GUIDE, content);
                update.put(StateKeys.NEXT_NODE, NEXT_EVAL);
                return update;
            }
            feedback = String.join("\n", problems);
            log.warn("攻略输出第 {}/{} 次未通过顺序校验：{}", attempt, maxAttempts, feedback);
            if (attempt < maxAttempts) {
                tokenSink.onRestart("攻略景点顺序与计划不一致，已重新生成");
            }
        }
        throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                "攻略生成输出持续不合格：" + feedback, chatClient.supplier(), false);
    }

    // ===================== 后处理：无来源事实句删除 =====================

    /**
     * 对三个分区分节执行「无来源事实句删除」（TASKS 2.7.2）。
     *
     * <p>行程序述中的钟点由时间线（工具/代码事实）供给、无法挂搜索来源序号，
     * 故 prompt 明确要求叙述不复述具体钟点；若模型仍写出带数字的无引用事实句，
     * 按定规删除并记原因——随后顺序校验会暴露"某景点被删掉"并触发重生成。</p>
     */
    private FilterOutcome filterUncitedFacts(GuideTextParser.Parsed parsed,
                                            GuideMaterialCollector.Material material) {
        int sourceCount = material.sources().size();
        List<String> removed = new ArrayList<>();
        String overview = filterSection("城市概览", parsed.overview(), sourceCount, removed);
        String notices = filterSection("注意事项", parsed.notices(), sourceCount, removed);
        List<GuideTextParser.DaySection> days = new ArrayList<>();
        for (GuideTextParser.DaySection day : parsed.days()) {
            String text = filterSection("第 " + day.daySeq() + " 天", day.text(), sourceCount, removed);
            days.add(new GuideTextParser.DaySection(day.daySeq(), day.title(), text));
        }
        if (!removed.isEmpty()) {
            log.warn("攻略后处理删除无来源事实句 {} 句（详见阶段日志）", removed.size());
        }
        return new FilterOutcome(new GuideTextParser.Parsed(overview, days, notices, parsed.itineraryPreamble(),
                parsed.overviewPresent(), parsed.itineraryPresent(), parsed.noticesPresent()), removed);
    }

    private static String filterSection(String label, String text, int sourceCount, List<String> removed) {
        UncitedFactSentenceFilter.Result result = UncitedFactSentenceFilter.filter(text, sourceCount);
        for (UncitedFactSentenceFilter.RemovedSentence sentence : result.removedSentences()) {
            removed.add(label + "：" + sentence.sentence() + "（" + sentence.reason() + "）");
        }
        return result.filteredText().isBlank() ? null : result.filteredText();
    }

    // ===================== 成品装配 =====================

    /** 分节结果 → {@link GuideContent}（全文由代码拼装，保证分区渲染与全文同源） */
    private GuideContent assemble(ItineraryTimeline timeline, FilterOutcome filtered,
                                  GuideMaterialCollector.Material material) {
        String overview = filtered.parsed().overview();
        if (material.degraded() || overview == null || overview.isBlank()) {
            // 无任何可引用来源时不采信模型自由发挥的概览，统一降级为引导语（禁止编造，§2.2/§14）
            overview = config.getOverviewFallback();
        }
        String notices = buildNotices(material.degraded() ? null : filtered.parsed().notices(), material);

        List<GuideContent.DayGuide> days = new ArrayList<>();
        for (ItineraryTimeline.DayTimeline day : timeline.getDays()) {
            GuideTextParser.DaySection section = filtered.parsed().days().stream()
                    .filter(s -> s.daySeq() == day.getDaySeq())
                    .findFirst().orElse(null);
            String title = "第 " + day.getDaySeq() + " 天（" + day.getDate() + " " + Weekdays.label(day.getDate()) + "）";
            days.add(GuideContent.DayGuide.builder()
                    .daySeq(day.getDaySeq())
                    .date(day.getDate())
                    .title(title)
                    .text(section == null || section.text() == null ? "（当日攻略暂缺）" : section.text())
                    .build());
        }

        StringBuilder text = new StringBuilder("## 城市概览\n\n").append(overview).append("\n\n## 行程安排\n");
        for (GuideContent.DayGuide day : days) {
            text.append("\n### ").append(day.getTitle()).append("\n\n").append(day.getText()).append('\n');
        }
        text.append("\n## 注意事项\n\n").append(notices);

        return GuideContent.builder()
                .cityOverview(overview)
                .days(days)
                .notices(notices)
                .text(text.toString())
                .sources(material.sources())
                .removedSentences(filtered.removed())
                .factsDegraded(material.degraded())
                .build();
    }

    /** 注意事项收尾：远期天气提示 + 敏感事项二次核实（均为建议性文字，无需引用） */
    private String buildNotices(String notices, GuideMaterialCollector.Material material) {
        StringBuilder sb = new StringBuilder();
        if (notices != null && !notices.isBlank()) {
            sb.append(notices);
        } else {
            sb.append(config.getNoticesFallback());
        }
        if (material.farWeather() && !sb.toString().contains("再次确认")) {
            sb.append("\n\n").append(config.getFarWeatherHint());
        }
        boolean sensitive = config.getSensitiveKeywords().stream().anyMatch(sb.toString()::contains);
        if (sensitive && !sb.toString().contains(config.getVerifyKeyword())) {
            sb.append("\n\n").append(config.getVerifyHint());
        }
        return sb.toString();
    }

    // ===================== prompt 素材组装 =====================

    /** 用户消息：背景摘要 + 逐日天气 + 已定时间线（唯一景点清单）+ 联网素材 + 写作要求 */
    private String buildUserMessage(BackgroundSchema background, ItineraryTimeline timeline,
                                    GuideMaterialCollector.Material material) {
        StringBuilder sb = new StringBuilder();
        sb.append("【用户背景】").append(describe(background)).append("\n\n");
        sb.append("【逐日天气】\n").append(material.weatherBlock()).append("\n\n");
        sb.append("【已定时间线】（顺序即游览顺序，不得改动；这是唯一允许出现在攻略中的景点清单）\n");
        for (ItineraryTimeline.DayTimeline day : timeline.getDays()) {
            sb.append("第 ").append(day.getDaySeq()).append(" 天 ").append(day.getDate())
                    .append("（").append(Weekdays.label(day.getDate())).append("）");
            if (day.getAreaSummary() != null) {
                sb.append("【").append(day.getAreaSummary()).append("】");
            }
            sb.append("：\n");
            List<ItineraryTimeline.Stop> stops = day.getStops() == null ? List.of() : day.getStops();
            for (ItineraryTimeline.Stop stop : stops) {
                sb.append("  ").append(stop.getSeq()).append(". ").append(stop.getPoiName())
                        .append("（").append(stop.getArriveTime()).append("~").append(stop.getDepartTime())
                        .append("，游玩 ").append(stop.getPlayDurationMinutes()).append(" 分钟）\n");
            }
        }
        sb.append("\n【联网搜索素材】（事实句只能引用以下序号）\n");
        if (material.degraded()) {
            sb.append("（本次未取到可引用的素材：城市概览与注意事项只能写一句引导语，禁止编造任何事实）\n");
        } else {
            sb.append(material.searchBlock()).append('\n');
        }
        if (material.farWeather()) {
            sb.append("\n【天气说明】行程含超出预报窗口的日期，这些日期只能写\"无预报，出行前再确认\"，"
                    + "禁止编造具体天气。\n");
        }
        sb.append("""
                
                【写作要求】
                1. 三个二级标题齐全：「## 城市概览」「## 行程安排」「## 注意事项」，除此外不输出其他二级标题。
                2. 行程安排节逐日一个小节，标题格式照抄「### 第 N 天（yyyy-MM-dd 周X）」；每天叙述中的景点名称照抄清单原名。
                3. 景点顺序严格按时间线，不增、不删、不调换；不得把某天景点写到另一天。
                4. 行程表已给出时刻，叙述中不要复述具体钟点数字（避免事实句缺少来源引用被删除），用"上午/午后/傍晚"等表述即可。
                5. 城市概览与注意事项的事实句必须带 [n] 来源序号；素材未覆盖的内容不写。""");
        return sb.toString();
    }

    /** 背景摘要（与日内编排同口径，便于模型知道同行人群与偏好） */
    private static String describe(BackgroundSchema background) {
        return "人员[成人=" + nz(background.getAdults())
                + "，儿童=" + nz(background.getChildren())
                + "，老人=" + nz(background.getElders()) + "]"
                + "，日期[" + background.getStartDate() + "~" + background.getEndDate() + "]"
                + "，目的地[" + background.getCity() + "]"
                + "，偏好" + nullSafe(background.getPreferences())
                + "，必去" + nullSafe(background.getMustVisitSpots());
    }

    private static String nullSafe(List<String> values) {
        return values == null || values.isEmpty() ? "[]" : values.toString();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    // ===================== 日志 =====================

    /** 人读排版：分区字数/引用数/删除句数，便于人工 review */
    private static void printGuide(GuideContent content) {
        StringBuilder sb = new StringBuilder("\n---------- 攻略成品 ----------\n");
        sb.append("城市概览：").append(length(content.getCityOverview())).append(" 字")
                .append("，来源总 ").append(content.getSources().size()).append(" 条")
                .append("，删除无来源事实句 ").append(content.getRemovedSentences().size()).append(" 句\n");
        for (GuideContent.DayGuide day : content.getDays()) {
            sb.append(day.getTitle()).append("：").append(length(day.getText())).append(" 字\n");
        }
        sb.append("注意事项：").append(length(content.getNotices())).append(" 字")
                .append("，素材降级=").append(content.isFactsDegraded()).append('\n');
        sb.append("引用来源：\n");
        content.getSources().forEach(s -> sb.append("  [").append(s.getIndex()).append("] ")
                .append(s.getTitle()).append(" - ").append(s.getUrl()).append('\n'));
        if (!content.getRemovedSentences().isEmpty()) {
            sb.append("删除明细：\n");
            content.getRemovedSentences().forEach(r -> sb.append("  - ").append(r).append('\n'));
        }
        log.info(sb.toString());
    }

    private static int length(String text) {
        return text == null ? 0 : text.length();
    }

    // ===================== State 读取 =====================

    /** 读背景：兼容引擎反序列化可能给出的 Map 形态 */
    private BackgroundSchema readBackground(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.BACKGROUND);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof BackgroundSchema background) {
            return background;
        }
        log.warn("background 非 BackgroundSchema 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 读时间线：兼容引擎反序列化可能给出的 Map 形态 */
    private ItineraryTimeline readTimeline(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.TIMELINE);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof ItineraryTimeline timeline) {
            return timeline;
        }
        log.warn("timeline 非 ItineraryTimeline 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 过滤后分节 + 删除明细 */
    private record FilterOutcome(GuideTextParser.Parsed parsed, List<String> removed) {
    }
}
