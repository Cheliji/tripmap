package com.tripmap.graph.node.candidate;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.constant.PoiCategory;
import com.tripmap.common.constant.PoiTagVocab;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.common.llm.StructuredOutputSpec;
import com.tripmap.graph.llm.PromptKeys;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.openhours.OpenHoursDay;
import com.tripmap.tool.poi.MustVisitConflict;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.poi.PoiSearchInput;
import com.tripmap.tool.poi.PoiSearchOutput;
import com.tripmap.tool.poi.PoiSearchTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 候选筛选节点（任务 3.5，设计说明书 §6.1）。
 *
 * <p><b>串联（3.5.1）</b>：偏好解析（LLM 按<b>整份背景</b>输出标签/分类权重，节点内局部
 * 变量不进 State；LLM 调用失败才降级为类别均匀覆盖 + rating 兜底）→ 硬过滤 + 标签加权召回
 * + 必去名称解析（一次数据库查询，收敛在 {@link PoiSearchTool}，不再由本节点查全城）→
 * LLM 受约束精筛 top-N（N≈天数×5）。</p>
 *
 * <p><b>ID 回库校验（3.5.2）</b>：精筛输出仅允许来自候选清单，清单外 ID 直接拒绝并重试
 * 一次（{@code maxRetries=1}），仍失败则降级为确定性截断（候选按 score 降序取前 N）。</p>
 *
 * <p><b>必去组合可行性预检（3.5.3）</b>：必去名称解析与硬过滤冲突已由 {@link PoiSearchTool}
 * 内聚完成（{@code mustVisitConflicts} 带名称与原因）；本节点补做「闭馆日」预检——必去景点在
 * 整个行程窗口内「每天都确定闭馆」即不可行；无解带原因回到对话环节
 * （{@link StateKeys#FILTER_REPLY} + 路由 {@link #NEXT_DIALOGUE}），不静默丢弃。</p>
 *
 * <p><b>输出</b>：{@link StateKeys#CANDIDATES}（精选候选，含必去钉住）、
 * {@link StateKeys#BACKGROUND}（回填 {@code mustVisitPoiIds} 作聚类锚点）、
 * {@link StateKeys#FILTER_REPLY}（通过时置空串）、{@link StateKeys#NEXT_NODE}
 * （成功 → {@link #NEXT_CLUSTER}；冲突 → {@link #NEXT_DIALOGUE}）。</p>
 */
public class CandidateFilterNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(CandidateFilterNode.class);

    /** 成功后的去向：空间聚类节点（3.6 落地，图装配时注册同名节点） */
    public static final String NEXT_CLUSTER = "cluster";

    /** 可行性冲突（名称无法解析/闭馆日/硬过滤冲突）后回到对话环节（背景收集节点） */
    public static final String NEXT_DIALOGUE = "collect_background";

    /** 精选条数倍数：N = 天数 × 5（设计说明书 §6.1；1~7 点/天的中位口径） */
    static final int PICK_PER_DAY = 5;

    private final StructuredChatClient structuredChatClient;
    private final PromptStore promptStore;
    private final PoiSearchTool poiSearchTool;

    public CandidateFilterNode(StructuredChatClient structuredChatClient,
                               PromptStore promptStore,
                               PoiSearchTool poiSearchTool) {
        this.structuredChatClient = structuredChatClient;
        this.promptStore = promptStore;
        this.poiSearchTool = poiSearchTool;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        BackgroundSchema background = readBackground(state);
        if (background == null || !isUsable(background)) {
            log.warn("候选筛选前置条件不满足（背景不完整），路由回对话环节");
            return routeDialogue(background, "出行背景还没确认完整，麻烦先补充一下～");
        }
        int dayCount = BackgroundRules.dayCount(background);
        log.info("候选筛选开始：城市={}，天数={}，必去原话={}", background.getCity(), dayCount,
                background.getMustVisitSpots());

        // ① 偏好解析：整份背景交给 LLM 赋权（不判断是否有偏好信号）；LLM 失败才降级
        boolean degraded = false;
        PreferenceWeights weights;
        try {
            weights = parsePreferences(background);
        } catch (ExternalApiException e) {
            log.warn("偏好解析 LLM 调用失败，降级为空权重 + rating 兜底: {}", e.getMessage());
            degraded = true;
            weights = PreferenceWeights.builder().tagWeights(Map.of()).categoryWeights(Map.of()).build();
        }

        // ② 硬过滤 + 标签加权召回 + 必去名称解析/冲突检测（一次数据库查询，收敛在 PoiSearchTool）
        PoiSearchOutput recalled = poiSearchTool.execute(buildSearchInput(background, weights));
        List<Long> mustVisitIds = mustVisitIdsOf(recalled.getCandidates());
        background.setMustVisitPoiIds(mustVisitIds);

        // ③ 必去组合可行性预检：工具返回的硬过滤/名称冲突 + 本节点补做闭馆日预检
        List<String> conflicts = new ArrayList<>();
        if (recalled.getMustVisitConflicts() != null) {
            recalled.getMustVisitConflicts().stream().map(CandidateFilterNode::conflictReason).forEach(conflicts::add);
        }
        conflicts.addAll(checkClosedDayConflicts(recalled.getCandidates(), background));
        if (!conflicts.isEmpty()) {
            return routeDialogue(background, String.join("；", conflicts));
        }

        // ④ LLM 受约束精筛 top-N（清单外 ID 拒绝重试一次，仍失败则确定性截断）
        List<PoiCandidate> candidates = recalled.getCandidates();
        int pickSize = effectivePickSize(dayCount, mustVisitIds.size(), candidates.size());
        List<PoiCandidate> selected = pickCandidates(background, candidates, mustVisitIds, pickSize, degraded);

        // ⑤ 组装输出并写 State（候选精选结果 + 必去回填 + 清空可行性回复）
        PoiSearchOutput finalOutput = PoiSearchOutput.builder()
                .candidates(List.copyOf(selected))
                .poolSize(recalled.getPoolSize())
                .poolExhausted(recalled.isPoolExhausted())
                .mustVisitConflicts(List.of())
                .build();
        log.info("候选筛选结束：召回池={}，精选={}（N={}），必去={}，路由 → {}",
                recalled.getPoolSize(), selected.size(), pickSize, mustVisitIds, NEXT_CLUSTER);

        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.BACKGROUND, background);
        update.put(StateKeys.CANDIDATES, finalOutput);
        update.put(StateKeys.FILTER_REPLY, "");
        update.put(StateKeys.NEXT_NODE, NEXT_CLUSTER);
        return update;
    }

    // ===================== 各阶段实现 =====================

    /** 偏好解析：LLM 按整份背景输出权重（prompt 与 Schema 同源存 prompts.md） */
    private PreferenceWeights parsePreferences(BackgroundSchema background) {
        PreferenceWeights weights = structuredChatClient.chatStructured(
                promptStore.get(PromptKeys.CANDIDATE_PREF, Map.of(
                        "tagVocab", PoiTagVocab.groupedPromptText(),
                        "categoryVocab", categoryVocabText())),
                "用户出行背景：\n" + describe(background),
                StructuredOutputSpec.<PreferenceWeights>builder()
                        .jsonSchema(promptStore.get(PromptKeys.CANDIDATE_PREF_SCHEMA))
                        .type(PreferenceWeights.class)
                        .build());
        log.info("偏好解析：标签权重={}，分类权重={}", weights.getTagWeights(), weights.getCategoryWeights());
        return weights;
    }

    /** 组装 POI 检索输入：门票上限 = 目的地预算（宽松上界），时长上限本节点不设（交 3.9 时间线） */
    private PoiSearchInput buildSearchInput(BackgroundSchema background, PreferenceWeights weights) {
        return PoiSearchInput.builder()
                .city(background.getCity())
                .ticketPriceCap(background.getBudget())
                .suggestDurationCapMinutes(null)
                .tagWeights(weights.getTagWeights() == null ? Map.of() : weights.getTagWeights())
                .categoryWeights(weights.getCategoryWeights() == null ? Map.of() : weights.getCategoryWeights())
                .mustVisitSpots(background.getMustVisitSpots() == null ? List.of() : background.getMustVisitSpots())
                .limit(40)
                .build();
    }

    /** 闭馆日预检（3.5.3）：必去景点在整段行程窗口内每天确定闭馆 → 冲突 */
    static List<String> checkClosedDayConflicts(List<PoiCandidate> candidates, BackgroundSchema background) {
        if (candidates == null || candidates.isEmpty()
                || background.getStartDate() == null || background.getEndDate() == null) {
            return List.of();
        }
        List<String> conflicts = new ArrayList<>();
        for (PoiCandidate c : candidates) {
            if (c.isMustVisit() && OpenHoursDay.closedEveryDay(c.getOpenHours(),
                    background.getStartDate(), background.getEndDate())) {
                conflicts.add("必去景点「" + c.getName() + "」在出行日期 "
                        + background.getStartDate() + "~" + background.getEndDate() + " 期间确定闭馆，"
                        + "建议调整日期或移除该景点");
            }
        }
        return conflicts;
    }

    /** 工具返回的冲突明细 → 人读文案 */
    private static String conflictReason(MustVisitConflict conflict) {
        if (conflict.getPoiId() == null) {
            return "没找到必去景点「" + conflict.getName() + "」，请确认名称或换一个";
        }
        return "必去景点「" + conflict.getName() + "」" + conflict.getReason();
    }

    /** 精筛条数：N = max(天数×5, 必去数)，收敛到候选池大小 */
    static int effectivePickSize(int dayCount, int mustVisitCount, int candidateCount) {
        int target = Math.max(dayCount * PICK_PER_DAY, mustVisitCount);
        return Math.min(Math.max(target, 1), candidateCount);
    }

    /** LLM 受约束精筛；清单外 ID 重试耗尽后降级为确定性截断 */
    private List<PoiCandidate> pickCandidates(BackgroundSchema background,
                                              List<PoiCandidate> candidates,
                                              List<Long> mustVisitIds,
                                              int pickSize,
                                              boolean degraded) {
        String diverseRule = degraded
                ? "类别均匀覆盖：尽量覆盖 8 个分类，避免扎堆同类景点（偏好解析失败，按评分与完整度兜底）。"
                : "按用户偏好与背景精选：偏好相关分类适当多选，兼顾行程天数内区域相对集中。";
        String system = promptStore.get(PromptKeys.CANDIDATE_PICK, Map.of(
                "target", String.valueOf(pickSize),
                "mustVisit", mustVisitIds.isEmpty() ? "（无）" : mustVisitIds.toString(),
                "diverse", diverseRule));
        String userMessage = "用户出行背景：\n" + describe(background)
                + "\n\n候选清单（仅允许选择以下 ID）：\n" + formatCandidates(candidates);

        StructuredOutputSpec<CandidatePick> pickSpec = StructuredOutputSpec.<CandidatePick>builder()
                .jsonSchema(promptStore.get(PromptKeys.CANDIDATE_PICK_SCHEMA))
                .type(CandidatePick.class)
                .idExtractor(pick -> pick.getPoiIds() == null ? List.of()
                        : pick.getPoiIds().stream().map(String::valueOf).toList())
                .idWhitelist(candidates.stream().map(c -> String.valueOf(c.getId())).toList())
                .maxRetries(1)   // 3.5.2：清单外 ID 拒绝并重试一次
                .build();

        CandidatePick pick;
        try {
            pick = structuredChatClient.chatStructured(system, userMessage, pickSpec);
            log.info("LLM 精筛返回 {} 个 ID", pick.getPoiIds() == null ? 0 : pick.getPoiIds().size());
        } catch (ExternalApiException e) {
            log.warn("LLM 受约束精筛持续输出清单外 ID，降级为确定性截断（前 {} 个候选）: {}",
                    pickSize, e.getMessage());
            pick = null;
        }
        return pick == null
                ? deterministicTruncate(candidates, pickSize)
                : finalizeSelection(candidates, pick.getPoiIds(), mustVisitIds, pickSize);
    }

    /** 确定性截断兜底：候选已按 score 降序且必去钉头，直接取前 N */
    static List<PoiCandidate> deterministicTruncate(List<PoiCandidate> candidates, int pickSize) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        return List.copyOf(candidates.subList(0, Math.min(pickSize, candidates.size())));
    }

    /** 合并 LLM 精选与必去：必去恒在头部、去重、截断到 N（必去永不被截掉） */
    static List<PoiCandidate> finalizeSelection(List<PoiCandidate> candidates,
                                                List<Long> pickedIds,
                                                List<Long> mustVisitIds,
                                                int pickSize) {
        Map<Long, PoiCandidate> byId = candidates.stream()
                .collect(Collectors.toMap(PoiCandidate::getId, Function.identity(), (a, b) -> a));
        Set<Long> ordered = new LinkedHashSet<>();
        for (Long id : mustVisitIds) {
            if (byId.containsKey(id)) {
                ordered.add(id);
            }
        }
        if (pickedIds != null) {
            for (Long id : pickedIds) {
                if (id != null && byId.containsKey(id)) {
                    ordered.add(id);
                }
            }
        }
        List<PoiCandidate> selected = ordered.stream().map(byId::get).toList();
        return List.copyOf(selected.size() > pickSize ? selected.subList(0, pickSize) : selected);
    }

    /** 钉住的必去候选 ID（按候选顺序） */
    private static List<Long> mustVisitIdsOf(List<PoiCandidate> candidates) {
        if (candidates == null) {
            return List.of();
        }
        return candidates.stream().filter(PoiCandidate::isMustVisit).map(PoiCandidate::getId).toList();
    }

    /** 可行性冲突：写回复 + 路由回对话环节；回填已解析必去 ID 的 background 一并写回（供重试复用） */
    private Map<String, Object> routeDialogue(BackgroundSchema background, String reply) {
        log.info("候选筛选可行性冲突，路由 → {}：{}", NEXT_DIALOGUE, reply);
        Map<String, Object> update = new HashMap<>();
        if (background != null) {
            update.put(StateKeys.BACKGROUND, background);
        }
        update.put(StateKeys.FILTER_REPLY, reply);
        update.put(StateKeys.NEXT_NODE, NEXT_DIALOGUE);
        return update;
    }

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
        log.warn("background 非 BackgroundSchema 形态（{}），按未收集处理", value.getClass().getName());
        return null;
    }

    /** 节点可用前置：城市 + 起止日期齐全（必填口径由背景收集节点保证，这里做防御） */
    private static boolean isUsable(BackgroundSchema background) {
        return background.getCity() != null && !background.getCity().isBlank()
                && background.getStartDate() != null && background.getEndDate() != null;
    }

    /** 分类词表展示文本（枚举声明顺序，保证 prompt 稳定） */
    private static String categoryVocabText() {
        return Arrays.stream(PoiCategory.values()).map(PoiCategory::getLabel)
                .collect(Collectors.joining("、"));
    }

    /** 背景中文可读描述（注入 prompt 与日志） */
    private static String describe(BackgroundSchema background) {
        return "人员[成人=" + nz(background.getAdults())
                + "，儿童=" + nz(background.getChildren())
                + "，老人=" + nz(background.getElders()) + "]"
                + "，日期[" + background.getStartDate() + "~" + background.getEndDate() + "]"
                + "，目的地[" + background.getCity() + "]"
                + "，预算[" + background.getBudget() + "]"
                + "，偏好" + nullSafe(background.getPreferences())
                + "，必去" + nullSafe(background.getMustVisitSpots());
    }

    /** 候选清单紧凑文本（id/名称/分类/标签/评分/门票/时长/简介截断） */
    private static String formatCandidates(List<PoiCandidate> candidates) {
        StringBuilder sb = new StringBuilder();
        for (PoiCandidate c : candidates) {
            sb.append('[').append(c.getId()).append("] ").append(c.getName())
                    .append(" | ").append(c.getCategory() == null ? "未知分类" : c.getCategory())
                    .append(" | 标签:").append(c.getTags() == null || c.getTags().isEmpty()
                            ? "无" : String.join("、", c.getTags()))
                    .append(" | 评分:").append(c.getRating() == null ? "未知" : c.getRating().toPlainString())
                    .append(" | 门票:").append(c.getTicketPrice() == null ? "未知" : c.getTicketPrice().toPlainString())
                    .append(" | 时长:").append(c.getSuggestDuration() == null ? "未知" : c.getSuggestDuration() + "分钟")
                    .append(" | ").append(abbreviate(c.getBrief()))
                    .append('\n');
        }
        return sb.toString();
    }

    private static String nullSafe(List<String> values) {
        return values == null || values.isEmpty() ? "[]" : values.toString();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "（无简介）";
        }
        return text.length() <= 60 ? text : text.substring(0, 60) + "…";
    }
}
