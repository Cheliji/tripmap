package com.tripmap.graph.eval;

import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.util.Weekdays;
import com.tripmap.tool.openhours.OpenHoursDay;
import com.tripmap.tool.poi.PoiCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 五项硬校验纯函数（任务 3.11.1，设计说明书 §7.1）——代码执行、零 Token 成本。
 *
 * <p><b>职责边界</b>：只读输入（时间线 + 背景 + 候选元数据 + 库内存在性集合），
 * 不调 LLM、不调外部 API、不查库（存在性由调用方先经 {@code PoiExistenceChecker} 查好传入），
 * 便于单测直接构造数据。所有阈值/估算参数由 {@link EvalConfig} 供给。</p>
 *
 * <p><b>五项口径</b>：</p>
 * <ol>
 *   <li>预算加总：门票 + 餐饮估算 + 市内交通估算 ≤ 目的地预算（{@link BudgetEstimate}）；</li>
 *   <li>日期覆盖：天数与起止日期推算一致、日期不重不漏、daySeq 与日期升序一致、全部落在窗口内；</li>
 *   <li>开放时间冲突：按到访日期推算星期，闭馆日/到访时段不落在开放时段内均判冲突
 *       （{@code open_hours} 未知不参与校验，§8.1 三态语义）；</li>
 *   <li>通勤指标：相邻两点 ≤ 上限；当日通勤占比 = 通勤合计 /（通勤 + 游玩 + 等待）≤ 上限
 *       （通勤数据缺失段不计入，与 3.9 装配口径一致）；</li>
 *   <li>实体存在性：时间线全部 POI ID 均在库且状态正常。</li>
 * </ol>
 *
 * <p><b>问题清单聚合</b>：同一校验项的违例聚合为一条 {@link EvalIssue}（detail 用「；」连接），
 * 让 §7.3 的路由只按"问题类型"决策、且每轮只回退一个节点。</p>
 */
public final class HardChecks {

    private static final Logger log = LoggerFactory.getLogger(HardChecks.class);

    private HardChecks() {
    }

    /**
     * 执行五项硬校验。
     *
     * @param timeline       时间线成品（不为 null）
     * @param background     用户背景（预算/人数/起止日期来源）
     * @param poiById        时间线站点对应的候选元数据（门票/开放时段；缺项按未知处理）
     * @param existingPoiIds 库内在库且状态正常的 POI ID 集合（{@code null} = 不校验存在性）
     * @param config         阈值与估算参数
     * @return 汇总报告（五项结果 + 结构化问题清单）
     */
    public static HardCheckReport evaluate(ItineraryTimeline timeline,
                                           BackgroundSchema background,
                                           Map<Long, PoiCandidate> poiById,
                                           Set<Long> existingPoiIds,
                                           EvalConfig config) {
        List<HardCheckResult> results = new ArrayList<>();
        List<EvalIssue> issues = new ArrayList<>();
        results.add(checkBudget(timeline, background, poiById, config, issues));
        results.add(checkDateCoverage(timeline, background, issues));
        results.add(checkOpenHours(timeline, poiById, issues));
        results.add(checkCommute(timeline, config, issues));
        results.add(checkEntityExistence(timeline, existingPoiIds, issues));

        boolean passed = results.stream().allMatch(HardCheckResult::isPassed);
        log.info("五项硬校验结束：{}（{} 项通过 / {} 项）",
                passed ? "全部通过" : "未通过",
                results.stream().filter(HardCheckResult::isPassed).count(), results.size());
        return HardCheckReport.builder()
                .passed(passed)
                .results(List.copyOf(results))
                .issues(List.copyOf(issues))
                .build();
    }

    // ===================== ① 预算加总 =====================

    static HardCheckResult checkBudget(ItineraryTimeline timeline, BackgroundSchema background,
                                       Map<Long, PoiCandidate> poiById, EvalConfig config,
                                       List<EvalIssue> issues) {
        if (background == null || background.getBudget() == null) {
            return HardCheckResult.builder().type(HardCheckType.BUDGET).passed(true)
                    .detail("缺少目的地预算，跳过预算加总校验").violations(List.of()).build();
        }
        BudgetEstimate estimate = estimateBudget(timeline, background, poiById, config);
        List<String> violations = new ArrayList<>();
        if (estimate.total().compareTo(background.getBudget()) > 0) {
            String detail = "预算估算合计 " + estimate.total().toPlainString()
                    + " 元（门票 " + estimate.tickets().toPlainString()
                    + " + 餐饮 " + estimate.meals().toPlainString()
                    + " + 市内交通 " + estimate.transport().toPlainString()
                    + "）超出目的地预算 " + background.getBudget().toPlainString() + " 元";
            violations.add(detail);
            issues.add(EvalIssue.builder()
                    .type(EvalIssueType.BUDGET)
                    .detail(detail)
                    .relatedPoiIds(List.of())
                    .forbiddenPairs(List.of())
                    .hard(true)
                    .build());
        }
        return HardCheckResult.builder()
                .type(HardCheckType.BUDGET)
                .passed(violations.isEmpty())
                .detail(estimate.describe(background.getBudget()))
                .violations(List.copyOf(violations))
                .build();
    }

    /** 预算三项估算（门票 + 餐饮 + 市内交通），纯计算 */
    static BudgetEstimate estimateBudget(ItineraryTimeline timeline, BackgroundSchema background,
                                         Map<Long, PoiCandidate> poiById, EvalConfig config) {
        List<ItineraryTimeline.DayTimeline> days = daysOf(timeline);
        BigDecimal tickets = BigDecimal.ZERO;
        int unknownTickets = 0;
        int commuteMinutes = 0;
        for (ItineraryTimeline.DayTimeline day : days) {
            commuteMinutes += nz(day.getTotalCommuteMinutes());
            for (ItineraryTimeline.Stop stop : stopsOf(day)) {
                PoiCandidate poi = poiById == null ? null : poiById.get(stop.getPoiId());
                BigDecimal price = poi == null ? null : poi.getTicketPrice();
                if (price == null) {
                    unknownTickets++;
                } else {
                    tickets = tickets.add(price);
                }
            }
        }
        int persons = BackgroundRules.totalPeople(background);
        BigDecimal meals = config.getMealCostPerPersonPerDay()
                .multiply(BigDecimal.valueOf((long) persons * days.size()));
        BigDecimal transport = config.getTransportCostPerPersonPerMinute()
                .multiply(BigDecimal.valueOf((long) commuteMinutes * persons))
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = tickets.add(meals).add(transport).setScale(2, RoundingMode.HALF_UP);
        return new BudgetEstimate(tickets.setScale(2, RoundingMode.HALF_UP),
                meals.setScale(2, RoundingMode.HALF_UP), transport, total, unknownTickets);
    }

    // ===================== ② 日期覆盖 =====================

    static HardCheckResult checkDateCoverage(ItineraryTimeline timeline, BackgroundSchema background,
                                             List<EvalIssue> issues) {
        List<ItineraryTimeline.DayTimeline> days = daysOf(timeline);
        List<String> violations = new ArrayList<>();
        LocalDate start = background == null ? null : background.getStartDate();
        LocalDate end = background == null ? null : background.getEndDate();
        int expected = BackgroundRules.dayCount(background);
        if (expected == 0) {
            violations.add("出行起止日期缺失或不合法，无法判定天数覆盖");
        } else if (days.size() != expected) {
            violations.add("行程实际 " + days.size() + " 天，与起止日期推算的 " + expected + " 天不一致");
        }

        Set<LocalDate> seen = new LinkedHashSet<>();
        for (int i = 0; i < days.size(); i++) {
            ItineraryTimeline.DayTimeline day = days.get(i);
            LocalDate date = day.getDate();
            if (date == null) {
                violations.add("第 " + (i + 1) + " 天缺少日期");
                continue;
            }
            if (day.getDaySeq() == null || day.getDaySeq() != i + 1) {
                violations.add("第 " + (i + 1) + " 天 daySeq=" + day.getDaySeq() + " 与日期升序序号不一致");
            }
            if (!seen.add(date)) {
                violations.add("日期 " + date + " 重复出现");
            }
            if (start != null && end != null && (date.isBefore(start) || date.isAfter(end))) {
                violations.add("日期 " + date + " 超出出行窗口 " + start + " ~ " + end);
            }
        }
        if (expected > 0) {
            List<LocalDate> missing = IntStream.range(0, expected)
                    .mapToObj(start::plusDays)
                    .filter(d -> !seen.contains(d))
                    .toList();
            if (!missing.isEmpty()) {
                violations.add("以下出行日期缺少行程：" + missing.stream()
                        .map(d -> d + "（" + Weekdays.label(d) + "）")
                        .collect(Collectors.joining("、")));
            }
        }
        if (!violations.isEmpty()) {
            issues.add(EvalIssue.builder()
                    .type(EvalIssueType.DATE_COVERAGE)
                    .detail(String.join("；", violations))
                    .relatedPoiIds(List.of())
                    .forbiddenPairs(List.of())
                    .hard(true)
                    .build());
        }
        String detail = "起止日期推算 " + expected + " 天（" + start + " ~ " + end + "），实际 "
                + days.size() + " 天：" + days.stream().map(d -> String.valueOf(d.getDate()))
                .collect(Collectors.joining("、"));
        return HardCheckResult.builder()
                .type(HardCheckType.DATE_COVERAGE)
                .passed(violations.isEmpty())
                .detail(detail)
                .violations(List.copyOf(violations))
                .build();
    }

    // ===================== ③ 开放时间冲突 =====================

    static HardCheckResult checkOpenHours(ItineraryTimeline timeline, Map<Long, PoiCandidate> poiById,
                                          List<EvalIssue> issues) {
        List<String> violations = new ArrayList<>();
        Set<Long> substituteIds = new LinkedHashSet<>();
        int checked = 0;
        for (ItineraryTimeline.DayTimeline day : daysOf(timeline)) {
            LocalDate date = day.getDate();
            if (date == null) {
                continue;
            }
            for (ItineraryTimeline.Stop stop : stopsOf(day)) {
                PoiCandidate poi = poiById == null ? null : poiById.get(stop.getPoiId());
                if (poi == null) {
                    continue;   // 元数据缺失：实体存在性校验负责，此项按未知放行
                }
                List<String> windows = OpenHoursDay.windowsOf(poi.getOpenHours(), date.getDayOfWeek());
                if (windows == null) {
                    continue;   // 未知不参与时间窗硬约束（§8.1 三态语义）
                }
                checked++;
                if (stop.getArriveTime() == null || stop.getDepartTime() == null) {
                    violations.add("「" + poi.getName() + "」" + date + " 缺少到离时刻，无法校验开放时间");
                    continue;
                }
                if (windows.isEmpty()) {
                    violations.add("「" + poi.getName() + "」" + date + "（" + Weekdays.label(date)
                            + "）确定闭馆，仍被排入行程");
                    addSubstitutes(day, substituteIds);
                    continue;
                }
                List<int[]> slots = parseWindows(windows);
                if (slots == null) {
                    continue;   // 时段结构非法（入库校验应已拦截），按未知放行
                }
                int arrive = toMinute(stop.getArriveTime());
                int depart = toMinute(stop.getDepartTime());
                boolean matched = slots.stream().anyMatch(w -> arrive >= w[0] && depart <= w[1]);
                if (!matched) {
                    violations.add("「" + poi.getName() + "」" + date + " 预计 " + stop.getArriveTime()
                            + "~" + stop.getDepartTime() + " 到访，不在当日开放时段 " + String.join("、", windows) + " 内");
                    addSubstitutes(day, substituteIds);
                }
            }
        }
        if (!violations.isEmpty()) {
            issues.add(EvalIssue.builder()
                    .type(EvalIssueType.OPEN_HOURS)
                    .detail(String.join("；", violations))
                    .relatedPoiIds(List.copyOf(substituteIds))
                    .forbiddenPairs(List.of())
                    .hard(true)
                    .build());
        }
        String detail = "按到访日期星期校验 " + checked + " 个站点开放时段（未知时段不参与），冲突 "
                + violations.size() + " 处";
        return HardCheckResult.builder()
                .type(HardCheckType.OPEN_HOURS)
                .passed(violations.isEmpty())
                .detail(detail)
                .violations(List.copyOf(violations))
                .build();
    }

    /** 冲突日的当日替补景点（启用替补修复的候选，§6.4 / §7.3） */
    private static void addSubstitutes(ItineraryTimeline.DayTimeline day, Set<Long> target) {
        if (day.getSubstitutePoiIds() != null) {
            target.addAll(day.getSubstitutePoiIds());
        }
    }

    // ===================== ④ 通勤指标 =====================

    static HardCheckResult checkCommute(ItineraryTimeline timeline, EvalConfig config, List<EvalIssue> issues) {
        List<String> violations = new ArrayList<>();
        List<String> forbiddenPairs = new ArrayList<>();
        Set<Long> relatedIds = new LinkedHashSet<>();
        List<String> ratios = new ArrayList<>();
        int maxAdjacent = 0;
        int missingSegments = 0;
        int limit = config.getMaxAdjacentCommuteMinutes();
        long limitPct = Math.round(config.getMaxCommuteRatio() * 100);

        for (ItineraryTimeline.DayTimeline day : daysOf(timeline)) {
            List<ItineraryTimeline.Stop> stops = stopsOf(day);
            int playAndWait = 0;
            int commuteFromStops = 0;
            for (int i = 0; i < stops.size(); i++) {
                ItineraryTimeline.Stop stop = stops.get(i);
                playAndWait += nz(stop.getPlayDurationMinutes()) + nz(stop.getWaitMinutes());
                Integer commute = stop.getCommutePrevMinutes();
                if (commute == null) {
                    missingSegments++;
                    continue;
                }
                if (i == 0) {
                    continue;
                }
                commuteFromStops += commute;
                maxAdjacent = Math.max(maxAdjacent, commute);
                if (commute > limit) {
                    ItineraryTimeline.Stop prev = stops.get(i - 1);
                    violations.add("第 " + nz(day.getDaySeq()) + " 天（" + day.getDate() + "）「" + prev.getPoiName()
                            + "」→「" + stop.getPoiName() + "」通勤 " + commute + " 分钟，超过相邻上限 " + limit + " 分钟");
                    forbiddenPairs.add(prev.getPoiId() + ":" + stop.getPoiId());
                    relatedIds.add(prev.getPoiId());
                    relatedIds.add(stop.getPoiId());
                }
            }
            int dayCommute = day.getTotalCommuteMinutes() == null ? commuteFromStops : day.getTotalCommuteMinutes();
            int busy = dayCommute + playAndWait;
            if (busy > 0) {
                double ratio = dayCommute / (double) busy;
                long pct = Math.round(ratio * 100);
                ratios.add("第 " + nz(day.getDaySeq()) + " 天 " + pct + "%");
                if (ratio > config.getMaxCommuteRatio() + 1e-9) {
                    violations.add("第 " + nz(day.getDaySeq()) + " 天（" + day.getDate() + "）通勤占比 " + pct
                            + "%（通勤 " + dayCommute + " 分钟 / 当日 " + busy + " 分钟），超过上限 " + limitPct + "%");
                }
            }
        }
        if (!violations.isEmpty()) {
            String detail = String.join("；", violations);
            if (forbiddenPairs.isEmpty()) {
                // 占比超标但没有任何超限相邻点对：聚类重解没有禁配依据（纯代码节点会产出同一结果），
                // 故不以禁配表回退，按不可局部修复处理（EvalRouter 仅对非空禁配表路由）。
                log.info("通勤指标未通过但无可回灌的禁配对（仅占比超标），不做聚类回退");
            }
            issues.add(EvalIssue.builder()
                    .type(EvalIssueType.COMMUTE)
                    .detail(detail)
                    .relatedPoiIds(List.copyOf(relatedIds))
                    .forbiddenPairs(List.copyOf(forbiddenPairs))
                    .hard(true)
                    .build());
        }
        String detail = "相邻最长 " + maxAdjacent + " 分钟（上限 " + limit + " 分钟），当日通勤占比 "
                + (ratios.isEmpty() ? "无" : String.join("、", ratios)) + "（上限 " + limitPct + "%）"
                + (missingSegments > 0 ? "，通勤数据缺失 " + missingSegments + " 段未计入指标" : "");
        return HardCheckResult.builder()
                .type(HardCheckType.COMMUTE)
                .passed(violations.isEmpty())
                .detail(detail)
                .violations(List.copyOf(violations))
                .build();
    }

    // ===================== ⑤ 实体存在性 =====================

    static HardCheckResult checkEntityExistence(ItineraryTimeline timeline, Set<Long> existingPoiIds,
                                                List<EvalIssue> issues) {
        Set<Long> allIds = new LinkedHashSet<>();
        for (ItineraryTimeline.DayTimeline day : daysOf(timeline)) {
            for (ItineraryTimeline.Stop stop : stopsOf(day)) {
                allIds.add(stop.getPoiId());
            }
        }
        if (existingPoiIds == null) {
            return HardCheckResult.builder().type(HardCheckType.ENTITY_EXISTENCE).passed(true)
                    .detail("未提供库内存在性集合，跳过实体存在性校验（测试/离线场景）")
                    .violations(List.of()).build();
        }
        List<Long> missing = allIds.stream().filter(id -> !existingPoiIds.contains(id)).sorted().toList();
        List<String> violations = new ArrayList<>();
        if (!missing.isEmpty()) {
            violations.add("以下 POI ID 不在库或状态非正常：" + missing);
            issues.add(EvalIssue.builder()
                    .type(EvalIssueType.ENTITY_EXISTENCE)
                    .detail(String.join("；", violations))
                    .relatedPoiIds(missing)
                    .forbiddenPairs(List.of())
                    .hard(true)
                    .build());
        }
        String detail = "时间线 " + allIds.size() + " 个 POI（去重）均在库且状态正常";
        return HardCheckResult.builder()
                .type(HardCheckType.ENTITY_EXISTENCE)
                .passed(violations.isEmpty())
                .detail(violations.isEmpty() ? detail : "时间线 " + allIds.size() + " 个 POI 中 " + missing.size() + " 个缺失")
                .violations(List.copyOf(violations))
                .build();
    }

    // ===================== 小件 =====================

    /** "HH:mm-HH:mm" 时段解析为当日分钟数对；解析失败返回 null（结构非法，入库校验应已拦截） */
    private static List<int[]> parseWindows(List<String> windows) {
        List<int[]> slots = new ArrayList<>(windows.size());
        for (String window : windows) {
            try {
                String[] parts = window.split("-");
                slots.add(new int[]{toMinute(LocalTime.parse(parts[0].trim())),
                        toMinute(LocalTime.parse(parts[1].trim()))});
            } catch (RuntimeException e) {
                log.warn("open_hours 时段解析失败，按未知放行：{}", window);
                return null;
            }
        }
        return slots;
    }

    private static int toMinute(LocalTime time) {
        return time.getHour() * 60 + time.getMinute();
    }

    private static List<ItineraryTimeline.DayTimeline> daysOf(ItineraryTimeline timeline) {
        return timeline == null || timeline.getDays() == null ? List.of() : timeline.getDays();
    }

    private static List<ItineraryTimeline.Stop> stopsOf(ItineraryTimeline.DayTimeline day) {
        return day.getStops() == null ? List.of() : day.getStops();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }
}
