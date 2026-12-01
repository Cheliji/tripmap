package com.tripmap.graph.node.arrange;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.common.llm.StructuredOutputSpec;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.llm.PromptKeys;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.CandidateDate;
import com.tripmap.graph.state.DayArrangeResult;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.DayCluster;
import com.tripmap.tool.commute.CommuteMatrixTool;
import com.tripmap.tool.commute.CommuteMode;
import com.tripmap.tool.commute.dto.CommuteMatrixInput;
import com.tripmap.tool.commute.dto.CommuteMatrixOutput;
import com.tripmap.tool.openhours.OpenHoursDay;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.weather.WeatherQueryTool;
import com.tripmap.tool.weather.dto.DailyWeather;
import com.tripmap.tool.weather.dto.WeatherQueryInput;
import com.tripmap.tool.weather.dto.WeatherQueryOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 日内编排节点（任务 3.7，设计说明书 v1.5 §6.3 两阶段编排链第一阶段）。
 *
 * <p><b>逐簇并发 LLM（3.7.1）</b>：聚类输出的每个簇独立发起一次 LLM 调用（k 路并发，
 * k≤7）。prompt 素材全部由工具/代码供给，LLM 只做编排不造事实（AGENTS.md 原则 1/2）：</p>
 * <ul>
 *   <li>簇内候选 POI（名称/分类/标签/建议时长/门票，来自聚类输出透传的 {@link PoiCandidate}）；</li>
 *   <li>簇内两两通勤矩阵——节点内按需调 2.4 {@link CommuteMatrixTool}（Redis 缓存，不进 State），
 *       是 LLM 排序的唯一位置事实依据；单点簇跳过（工具契约 ≥2 点）；</li>
 *   <li>各 POI open_hours 按行程窗口逐日展开（{@link OpenHoursDay#windowsOf}，未知按 24h 开放）；</li>
 *   <li>行程窗口逐日天气（一次调用 2.3 {@link WeatherQueryTool}；超预报窗口显式标注
 *       「无预报」，prompt 明令禁止编造）；</li>
 *   <li>用户背景摘要。</li>
 * </ul>
 *
 * <p><b>输出校验（3.7.2）</b>：统一走 {@link StructuredChatClient} 结构化封装（JSON Schema +
 * ID 回库校验，清单外 poiId 拒绝重问）；节点级补两项代码校验——簇内 POI 全覆盖
 * （不增不减不重复）、candidateDates 限行程窗口内且每天恰好一条——不合格带原因重问
 * （最多 {@value #MAX_REASK} 次）。LLM 持续失败时的降级兜底（枚举序/静态规则）暂不做
 * ——Agent 项目 LLM 不可用则整体不可用，预留 TODO 扩展点。</p>
 *
 * <p><b>温度说明</b>：TASKS 3.7.2 的 temperature=0 由统一 ChatClient 配置
 * （{@code tripmap.llm.temperature}）承担，当前抽象不支持按节点覆写；JSON Schema +
 * ID 白名单 + 节点校验环共同保证输出合格性。</p>
 *
 * <p><b>输出</b>：{@link StateKeys#DAY_ARRANGE}（按 clusterSeq 升序的 {@link DayArrangeResult}
 * 列表，簇编号无日期语义）、{@link StateKeys#NEXT_NODE}（→ {@link #NEXT_DATE_ARRANGE}，
 * 日期由 3.8 日期编排节点统一落实）。</p>
 */
public class DayArrangeNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(DayArrangeNode.class);

    /** 成功后的去向：日期编排节点（3.8 落地，图装配时注册同名节点） */
    public static final String NEXT_DATE_ARRANGE = "date_arrange";

    /** 天气工具单次查询天数上限（WeatherQueryTool 契约 1~15 天；超窗日期按「无预报」处理） */
    private static final int WEATHER_MAX_DAYS = 15;

    /** 节点级重问次数（全覆盖/日期窗口校验失败时；StructuredChatClient 内部 Schema/ID 重试之外的补充） */
    static final int MAX_REASK = 1;

    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM-dd");

    private final StructuredChatClient structuredChatClient;
    private final PromptStore promptStore;
    private final CommuteMatrixTool commuteMatrixTool;
    private final WeatherQueryTool weatherQueryTool;
    private final CommuteMode commuteMode;

    /**
     * @param commuteMode 簇内通勤矩阵出行方式（装配层注入；MVP 游客市内通勤主方式为公交，
     *                    与硬校验 #4 通勤指标同口径）
     */
    public DayArrangeNode(StructuredChatClient structuredChatClient,
                          PromptStore promptStore,
                          CommuteMatrixTool commuteMatrixTool,
                          WeatherQueryTool weatherQueryTool,
                          CommuteMode commuteMode) {
        this.structuredChatClient = structuredChatClient;
        this.promptStore = promptStore;
        this.commuteMatrixTool = commuteMatrixTool;
        this.weatherQueryTool = weatherQueryTool;
        this.commuteMode = commuteMode;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        BackgroundSchema background = readBackground(state);
        ClusterOutput clusters = readClusters(state);
        // 本节点只会在背景完备、聚类成功后运行，前置缺失属图装配错误，快速失败（不进对话环节）
        if (background == null || background.getStartDate() == null || background.getEndDate() == null) {
            throw new IllegalStateException("日内编排前置条件不满足：背景缺失或日期不全（应由上游节点保证，属图装配错误）");
        }
        if (clusters == null || clusters.getClusters() == null || clusters.getClusters().isEmpty()) {
            throw new IllegalStateException("日内编排前置条件不满足：聚类结果缺失（应由聚类节点保证，属图装配错误）");
        }

        int dayCount = BackgroundRules.dayCount(background);
        List<LocalDate> window = IntStream.range(0, dayCount)
                .mapToObj(background.getStartDate()::plusDays)
                .toList();
        Map<String, DailyWeather> weatherByDate = queryWeather(background, dayCount);
        log.info("日内编排开始：{} 个簇并发，窗口={}~{}（{} 天），通勤方式={}",
                clusters.getClusters().size(), window.get(0), window.get(window.size() - 1),
                dayCount, commuteMode.getLabel());

        List<DayArrangeResult> results = arrangeAllClusters(clusters.getClusters(), background, window, weatherByDate);
        results.sort(java.util.Comparator.comparing(DayArrangeResult::getClusterSeq));
        log.info("日内编排结束：{} 条簇内编排就绪，路由 → {}", results.size(), NEXT_DATE_ARRANGE);

        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.DAY_ARRANGE, results);
        update.put(StateKeys.NEXT_NODE, NEXT_DATE_ARRANGE);
        return update;
    }

    // ===================== 并发编排 =====================

    /** k 路并发：每簇一个任务（通勤矩阵 + LLM 编排）；单簇失败即整体失败（3.7.2 不做降级兜底） */
    private List<DayArrangeResult> arrangeAllClusters(List<DayCluster> dayClusters,
                                                      BackgroundSchema background,
                                                      List<LocalDate> window,
                                                      Map<String, DailyWeather> weatherByDate) {
        ExecutorService pool = Executors.newFixedThreadPool(dayClusters.size(), namedDaemonFactory("day-arrange-"));
        try {
            List<CompletableFuture<DayArrangeResult>> futures = dayClusters.stream()
                    .map(cluster -> CompletableFuture.supplyAsync(
                            () -> arrangeCluster(cluster, background, window, weatherByDate), pool))
                    .toList();
            List<DayArrangeResult> results = new ArrayList<>(futures.size());
            for (CompletableFuture<DayArrangeResult> future : futures) {
                try {
                    results.add(future.join());
                } catch (CompletionException e) {
                    if (e.getCause() instanceof RuntimeException cause) {
                        throw cause;
                    }
                    throw e;
                }
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 单簇编排：通勤矩阵 → prompt 组装 → 结构化 LLM（含节点级校验重问环） */
    private DayArrangeResult arrangeCluster(DayCluster cluster,
                                            BackgroundSchema background,
                                            List<LocalDate> window,
                                            Map<String, DailyWeather> weatherByDate) {
        List<PoiCandidate> points = cluster.getPoints();
        if (points == null || points.isEmpty()) {
            throw new IllegalStateException("簇 " + cluster.getClusterSeq() + " 为空（聚类输出异常，属上游 bug）");
        }
        List<Long> poiIds = points.stream().map(PoiCandidate::getId).toList();
        log.info("簇 {} 编排开始：{} 个景点 {}", cluster.getClusterSeq(), points.size(), poiIds);

        // ① 簇内通勤矩阵（LLM 排序的事实依据；单点簇无矩阵，不调用工具——工具契约 ≥2 点）
        CommuteMatrixOutput matrix = points.size() >= 2
                ? commuteMatrixTool.execute(CommuteMatrixInput.builder().poiIds(poiIds).mode(commuteMode).build())
                : null;

        // ② prompt 素材 + 结构化契约（ID 白名单 = 簇内全集，清单外 poiId 直接拒绝重问）
        String userMessage = buildUserMessage(points, background, window, weatherByDate, matrix);
        String system = promptStore.get(PromptKeys.ARRANGE_DAY);
        StructuredOutputSpec<ArrangeProposal> spec = StructuredOutputSpec.<ArrangeProposal>builder()
                .jsonSchema(promptStore.get(PromptKeys.ARRANGE_DAY_SCHEMA))
                .type(ArrangeProposal.class)
                .idExtractor(p -> p.getOrderedPoiIds() == null ? List.of()
                        : p.getOrderedPoiIds().stream().map(String::valueOf).toList())
                .idWhitelist(poiIds.stream().map(String::valueOf).toList())
                .maxRetries(1)   // 3.7.2：清单外 poiId 拒绝重问一次
                .build();

        // ③ 节点级校验环：全覆盖（不增不减不重复）+ 日期限窗口内且每天恰好一条；不合格带原因重问
        String feedback = null;
        for (int attempt = 1; attempt <= 1 + MAX_REASK; attempt++) {
            String message = feedback == null ? userMessage
                    : userMessage + "\n\n【修正要求】你上一次的输出存在以下问题，请逐项修正后重新输出：\n" + feedback;
            ArrangeProposal proposal = structuredChatClient.chatStructured(system, message, spec);
            List<String> problems = validateProposal(proposal, poiIds, window);
            if (problems.isEmpty()) {
                DayArrangeResult result = toResult(cluster.getClusterSeq(), proposal);
                log.info("簇 {} 编排完成：顺序={}，日期评分={}", cluster.getClusterSeq(),
                        result.getOrderedPoiIds(),
                        result.getCandidateDates().stream()
                                .map(d -> d.getDate() + "=" + d.getScore() + "分")
                                .collect(Collectors.joining("，")));
                return result;
            }
            feedback = String.join("\n", problems);
            log.warn("簇 {} 编排输出第 {}/{} 次未通过节点校验：{}",
                    cluster.getClusterSeq(), attempt, 1 + MAX_REASK, feedback);
        }
        // TODO(3.7.2)：LLM 持续失败时的降级兜底（枚举序/静态规则）暂不做——Agent 项目 LLM 不可用则整体不可用，预留扩展点
        throw new ExternalApiException(ResultCode.EXTERNAL_LLM.getCode(),
                "簇 " + cluster.getClusterSeq() + " 日内编排输出持续不合格：" + feedback, "LLM", false);
    }

    // ===================== 输出校验（3.7.2） =====================

    /**
     * 节点级校验：① orderedPoiIds 恰为簇内全集（不增——白名单已挡、此处双保险；不减、不重复）；
     * ② candidateDates 日期限行程窗口内、窗口内每天恰好一条（score 1~5 由 Schema 约束）。
     *
     * @return 问题清单（空 = 通过），逐条作为重问反馈
     */
    static List<String> validateProposal(ArrangeProposal proposal, List<Long> clusterPoiIds, List<LocalDate> window) {
        List<String> problems = new ArrayList<>();

        List<Long> ordered = proposal.getOrderedPoiIds() == null ? List.of() : proposal.getOrderedPoiIds();
        Set<Long> seen = new LinkedHashSet<>(ordered);
        if (seen.size() != ordered.size()) {
            problems.add("orderedPoiIds 存在重复 ID，必须每个景点恰好出现一次");
        }
        List<Long> missing = clusterPoiIds.stream().filter(id -> !seen.contains(id)).toList();
        if (!missing.isEmpty()) {
            problems.add("orderedPoiIds 遗漏了簇内景点 ID：" + missing + "（必须恰好覆盖簇内全部 ID，不增不减）");
        }

        List<ArrangeProposal.DateScore> dates =
                proposal.getCandidateDates() == null ? List.of() : proposal.getCandidateDates();
        Set<LocalDate> windowSet = new LinkedHashSet<>(window);
        Set<LocalDate> scored = new LinkedHashSet<>();
        for (ArrangeProposal.DateScore ds : dates) {
            final LocalDate date;
            try {
                date = LocalDate.parse(ds.getDate() == null ? "" : ds.getDate());
            } catch (RuntimeException e) {
                problems.add("日期格式非法（应为 yyyy-MM-dd）：" + ds.getDate());
                continue;
            }
            if (!windowSet.contains(date)) {
                problems.add("日期超出行程窗口（" + window.get(0) + " ~ " + window.get(window.size() - 1) + "）：" + date);
            } else if (!scored.add(date)) {
                problems.add("日期重复评分：" + date + "（窗口内每天恰好一条）");
            }
        }
        List<LocalDate> unscored = window.stream().filter(d -> !scored.contains(d)).toList();
        if (!unscored.isEmpty()) {
            problems.add("以下行程日缺少评分：" + unscored + "（candidateDates 必须覆盖窗口内每一天）");
        }
        return problems;
    }

    /** 校验通过的 LLM 输出 → State 载体（date 字符串 → LocalDate） */
    private static DayArrangeResult toResult(int clusterSeq, ArrangeProposal proposal) {
        return DayArrangeResult.builder()
                .clusterSeq(clusterSeq)
                .orderedPoiIds(List.copyOf(proposal.getOrderedPoiIds()))
                .candidateDates(proposal.getCandidateDates().stream()
                        .map(d -> CandidateDate.builder()
                                .date(LocalDate.parse(d.getDate()))
                                .score(d.getScore())
                                .reason(d.getReason())
                                .build())
                        .toList())
                .build();
    }

    // ===================== prompt 素材组装 =====================

    /** 天气一次查询覆盖整段窗口（超 15 天尾部按「无预报」处理，不调用工具） */
    private Map<String, DailyWeather> queryWeather(BackgroundSchema background, int dayCount) {
        int days = Math.min(dayCount, WEATHER_MAX_DAYS);
        WeatherQueryOutput output = weatherQueryTool.execute(WeatherQueryInput.builder()
                .city(background.getCity())
                .startDate(background.getStartDate())
                .days(days)
                .build());
        Map<String, DailyWeather> byDate = new HashMap<>();
        if (output.getDaily() != null) {
            for (DailyWeather d : output.getDaily()) {
                if (d.getDate() != null) {
                    byDate.put(d.getDate(), d);
                }
            }
        }
        return byDate;
    }

    /** 用户消息：背景摘要 + 窗口逐日天气 + 簇内景点清单（含逐日开放时段）+ 通勤矩阵 */
    private String buildUserMessage(List<PoiCandidate> points,
                                    BackgroundSchema background,
                                    List<LocalDate> window,
                                    Map<String, DailyWeather> weatherByDate,
                                    CommuteMatrixOutput matrix) {
        StringBuilder sb = new StringBuilder();
        sb.append("【用户背景】\n").append(describe(background)).append("\n\n");

        sb.append("【行程窗口与逐日天气】（日期评分的事实依据；标注「无预报」的日期禁止编造天气）\n");
        for (LocalDate date : window) {
            sb.append(date).append('（').append(weekdayLabel(date)).append("）天气：")
                    .append(weatherLine(weatherByDate.get(date.toString()))).append('\n');
        }

        sb.append("\n【本簇景点清单】（仅允许使用以下 ID；本簇为同一区域，安排在同一天游览）\n");
        for (PoiCandidate c : points) {
            sb.append('[').append(c.getId()).append("] ").append(c.getName())
                    .append(" | ").append(c.getCategory() == null ? "未知分类" : c.getCategory())
                    .append(" | 标签：").append(c.getTags() == null || c.getTags().isEmpty()
                            ? "无" : String.join("、", c.getTags()))
                    .append(" | 建议时长：").append(c.getSuggestDuration() == null
                            ? "未知（按 90 分钟估）" : c.getSuggestDuration() + " 分钟")
                    .append(" | 门票：").append(c.getTicketPrice() == null
                            ? "未知" : c.getTicketPrice().stripTrailingZeros().toPlainString() + " 元")
                    .append('\n');
            sb.append("    开放时段：").append(openHoursLine(c.getOpenHours(), window)).append('\n');
        }

        sb.append("\n【簇内通勤矩阵】（").append(commuteMode.getLabel())
                .append("，单位分钟；排序的唯一位置事实依据）\n");
        sb.append(matrixText(matrix));
        return sb.toString();
    }

    /** 单日天气行：降级/缺失 → 「无预报」（禁止编造，设计说明书 §6.3） */
    private static String weatherLine(DailyWeather d) {
        if (d == null || d.isDegraded()) {
            return "无预报（临近出行再查）";
        }
        return nvl(d.getDayCondition()) + "转" + nvl(d.getNightCondition())
                + "，" + nvl(d.getTempMinC()) + "~" + nvl(d.getTempMaxC()) + "°C"
                + "，降水概率 " + nvl(d.getPrecipProbabilityPct()) + "%";
    }

    /** 单景点开放时段行：按窗口逐日展开（未知按 24h 开放口径说明，闭馆日显式标注） */
    private static String openHoursLine(String openHoursJson, List<LocalDate> window) {
        if (openHoursJson == null || openHoursJson.isBlank()) {
            return "未知（按 24h 开放处理）";
        }
        return window.stream()
                .map(date -> {
                    List<String> windows = OpenHoursDay.windowsOf(openHoursJson, date.getDayOfWeek());
                    String label = date.format(MONTH_DAY) + "(" + weekdayLabel(date) + ")";
                    if (windows == null) {
                        return label + " 未知（按 24h 开放处理）";
                    }
                    if (windows.isEmpty()) {
                        return label + " 闭馆";
                    }
                    return label + " " + String.join("、", windows);
                })
                .collect(Collectors.joining("；"));
    }

    /** 通勤矩阵文本（分钟，一位小数；"-" = 数据缺失；单点簇无矩阵） */
    private static String matrixText(CommuteMatrixOutput matrix) {
        if (matrix == null) {
            return "（本簇仅 1 个景点，无通勤矩阵）\n";
        }
        List<Long> ids = matrix.getPoiIds();
        long[][] m = matrix.getDurationsSeconds();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%10s", ""));
        for (Long id : ids) {
            sb.append(String.format("%10d", id));
        }
        sb.append('\n');
        for (int i = 0; i < ids.size(); i++) {
            sb.append(String.format("%10d", ids.get(i)));
            for (int j = 0; j < ids.size(); j++) {
                sb.append(m[i][j] < 0
                        ? String.format("%10s", "-")
                        : String.format("%10.1f", m[i][j] / 60.0));
            }
            sb.append('\n');
        }
        if (matrix.getMissingPairs() != null && !matrix.getMissingPairs().isEmpty()) {
            sb.append("（\"-\" 为数据缺失对：").append(String.join("、", matrix.getMissingPairs())).append("）\n");
        }
        return sb.toString();
    }

    // ===================== 工具方法 =====================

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

    /** 读聚类结果：兼容引擎反序列化可能给出的 Map 形态 */
    private ClusterOutput readClusters(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.CLUSTERS);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof ClusterOutput clusters) {
            return clusters;
        }
        log.warn("clusters 非 ClusterOutput 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 背景中文可读描述（注入 prompt，与 3.5 同口径） */
    private static String describe(BackgroundSchema background) {
        return "人员[成人=" + nz(background.getAdults())
                + "，儿童=" + nz(background.getChildren())
                + "，老人=" + nz(background.getElders()) + "]"
                + "，日期[" + background.getStartDate() + "~" + background.getEndDate() + "]"
                + "，目的地[" + background.getCity() + "]"
                + "，偏好" + nullSafe(background.getPreferences())
                + "，必去" + nullSafe(background.getMustVisitSpots());
    }

    private static String weekdayLabel(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return switch (day) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    private static String nullSafe(List<String> values) {
        return values == null || values.isEmpty() ? "[]" : values.toString();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static String nvl(Object value) {
        return value == null ? "-" : String.valueOf(value);
    }

    private static ThreadFactory namedDaemonFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + seq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }
}
