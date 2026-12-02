package com.tripmap.graph.node.timeline;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.constant.PoiTagVocab;
import com.tripmap.common.exception.BizException;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.node.arrange.ClusterDayArranger;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.DateMapping;
import com.tripmap.graph.state.DayArrangeResult;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.graph.util.Weekdays;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.DayCluster;
import com.tripmap.tool.commute.CommuteMatrixTool;
import com.tripmap.tool.commute.dto.CommuteMatrixInput;
import com.tripmap.tool.commute.dto.CommuteMatrixOutput;
import com.tripmap.tool.openhours.OpenHoursDay;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.weather.dto.DailyWeather;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 时间线组装节点（任务 3.9，设计说明书 §6.4）——确定性代码装配，本身零 LLM 直排。
 *
 * <p><b>装配口径（3.9.1，§6.4）</b>：出发时刻（配置，默认 09:00）+ 段间通勤
 * （簇内通勤矩阵，Redis 缓存与 3.7 同 key 零配额增量）+ 等开门（wait）+
 * 游玩时长×1.2 buffer（suggest_duration 缺失按 category 默认时长表补齐，任务 2.2.1
 * 下游契约）→ 当日逐站时刻表。午餐时段 11:30~14:00 为软规则：单站游玩明显压占
 * 正餐时间才提示重问，不再直接判无解。</p>
 *
 * <p><b>违例处理（3.9.1/3.9.2，§6.3"带违例原因局部重问该簇，不整轮重跑"）</b>：</p>
 * <ol>
 *   <li>可重排修复的违例（到达错过当日开放时段、游玩超关门、夜景排得过早、
 *       通勤数据缺失相邻、午餐压占、收尾过晚）→ 经 {@link ClusterDayArranger}
 *       带违例清单局部重问该簇（只调簇内顺序，日期已定为终稿），最多重问
 *       {@code maxReask} 次；单点簇重排无解，跳过直接进最终装配；</li>
 *   <li>重问耗尽 → <b>最终装配</b>保证产出：错过开放时段/超关门的站降级移入
 *       当日替补；收尾过晚循环裁尾（末站入替补）；等日落超限/通勤缺失/午餐压占
 *       降级为提示记录在 {@code violations}；</li>
 *   <li>当日确定闭馆的站重排无解，直接移除并记提示（闭馆日不能作替补）；
 *       全天无可排站点抛 300002（规划不可行）。</li>
 * </ol>
 *
 * <p><b>夜景装配校验（3.9.2，§6.4）</b>：标签含「夜景」的站不早于日落近似时刻
 * （配置化）开始；等待 ≤ 上限自动记 wait，超上限先重问后强制等待并记提示。</p>
 *
 * <p><b>替补（3.9.2，§6.4 每簇 1~2 个替补的落点）</b>：替补 = 装配降级产生
 * 「当日开放但未排入」的点（裁尾/错过时段/超关门），数量由簇规模与单日容量自然
 * 决定（典型 0~2 个）；应对闭馆/约满/天气时可直接换入。</p>
 *
 * <p><b>输出</b>：{@link StateKeys#TIMELINE}（按日期升序）、{@link StateKeys#DAY_ARRANGE}
 * （局部重问后的新顺序回写，保持 State 一致）、{@link StateKeys#NEXT_NODE}
 * （→ {@link #NEXT_GUIDE}）。</p>
 */
public class TimelineNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(TimelineNode.class);

    /** 成功后的去向：攻略生成节点（3.10 落地，图装配时注册同名节点） */
    public static final String NEXT_GUIDE = "guide";

    private final ClusterDayArranger clusterDayArranger;
    private final CommuteMatrixTool commuteMatrixTool;
    private final TimelineConfig config;

    public TimelineNode(ClusterDayArranger clusterDayArranger,
                        CommuteMatrixTool commuteMatrixTool,
                        TimelineConfig config) {
        this.clusterDayArranger = clusterDayArranger;
        this.commuteMatrixTool = commuteMatrixTool;
        this.config = config;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        BackgroundSchema background = readBackground(state);
        ClusterOutput clusters = readClusters(state);
        List<DayArrangeResult> dayArrange = readDayArrange(state);
        DateMapping dateMapping = readDateMapping(state);
        // 本节点只会在日期编排成功后运行，前置缺失属图装配错误，快速失败（不进对话环节）
        if (background == null || background.getStartDate() == null || background.getEndDate() == null
                || clusters == null || clusters.getClusters() == null
                || dayArrange == null || dayArrange.isEmpty()
                || dateMapping == null || dateMapping.getClusterToDate() == null
                || dateMapping.getClusterToDate().isEmpty()) {
            throw new IllegalStateException("时间线组装前置条件不满足：背景/聚类/日内编排/日期映射缺失（应由上游节点保证，属图装配错误）");
        }
        int dayCount = BackgroundRules.dayCount(background);
        List<LocalDate> window = IntStream.range(0, dayCount)
                .mapToObj(background.getStartDate()::plusDays)
                .toList();

        Map<Integer, DayCluster> clusterBySeq = clusters.getClusters().stream()
                .collect(Collectors.toMap(DayCluster::getClusterSeq, Function.identity()));
        Map<Integer, DayArrangeResult> arrangeBySeq = new LinkedHashMap<>();
        dayArrange.forEach(r -> arrangeBySeq.put(r.getClusterSeq(), r));

        LazyWeather weather = new LazyWeather(background);
        // 按日期升序装配：daySeq = 出行第 N 天（簇编号无日期语义，v1.5）
        List<Map.Entry<Integer, LocalDate>> plan = dateMapping.getClusterToDate().entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .toList();
        log.info("时间线组装开始：{} 天，窗口={}~{}，出发 {}，收尾上限 {}",
                plan.size(), window.get(0), window.get(window.size() - 1),
                config.getDayStartTime(), config.getLatestEndTime());

        List<ItineraryTimeline.DayTimeline> days = new ArrayList<>();
        int daySeq = 1;
        for (Map.Entry<Integer, LocalDate> entry : plan) {
            Integer clusterSeq = entry.getKey();
            LocalDate date = entry.getValue();
            DayCluster cluster = clusterBySeq.get(clusterSeq);
            DayArrangeResult arrange = arrangeBySeq.get(clusterSeq);
            if (cluster == null || arrange == null) {
                throw new IllegalStateException("日期映射引用了未知簇 " + clusterSeq + "（3.8 双射校验应已拦截，属上游 bug）");
            }
            if (!window.contains(date)) {
                throw new IllegalStateException("日期映射超出窗口：" + date + "（3.8 窗口校验应已拦截，属上游 bug）");
            }
            CommuteMatrixOutput matrix = cluster.getPoints().size() >= 2
                    ? commuteMatrixTool.execute(CommuteMatrixInput.builder()
                            .poiIds(cluster.getPoints().stream().map(PoiCandidate::getId).toList())
                            .mode(clusterDayArranger.commuteMode())
                            .build())
                    : null;
            DayAssembly assembly = assembleDay(cluster, arrange, date, matrix, background, window, weather);
            ItineraryTimeline.DayTimeline day = assembly.day();
            day.setDaySeq(daySeq++);
            days.add(day);
            if (assembly.rearranged() != null) {
                // 局部重问后的新顺序回写，保持 State 与成品一致（攻略/评测手递手）
                arrangeBySeq.put(clusterSeq, assembly.rearranged());
            }
            log.info("第 {} 天（{} {}，簇 {}）装配完成：{} 站，通勤合计 {} 分钟，替补 {}，提示 {} 条",
                    day.getDaySeq(), date, Weekdays.label(date), clusterSeq,
                    day.getStops().size(), day.getTotalCommuteMinutes(),
                    day.getSubstitutePoiIds(), day.getViolations().size());
        }

        ItineraryTimeline timeline = ItineraryTimeline.builder().days(days).build();
        log.info("时间线组装结束：{} 天，路由 → {}", days.size(), NEXT_GUIDE);
        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.TIMELINE, timeline);
        update.put(StateKeys.DAY_ARRANGE, arrangeBySeq.values().stream()
                .sorted(Comparator.comparing(DayArrangeResult::getClusterSeq))
                .toList());
        update.put(StateKeys.NEXT_NODE, NEXT_GUIDE);
        return update;
    }

    // ===================== 单日装配（含局部重问环） =====================

    /** 单簇单日装配：装配 → 违例局部重问（≤maxReask）→ 最终装配（降级保证产出） */
    private DayAssembly assembleDay(DayCluster cluster, DayArrangeResult arrange, LocalDate date,
                                    CommuteMatrixOutput matrix, BackgroundSchema background,
                                    List<LocalDate> window, LazyWeather weather) {
        Map<Long, PoiCandidate> poiById = cluster.getPoints().stream()
                .collect(Collectors.toMap(PoiCandidate::getId, Function.identity()));
        List<Long> order = new ArrayList<>(arrange.getOrderedPoiIds());
        DayArrangeResult rearranged = null;

        // ① 装配 + 局部重问环；单点簇重排无解，直接进最终装配
        DayWalk walk = null;
        int maxReask = order.size() >= 2 ? config.getMaxReask() : 0;
        for (int attempt = 0; attempt <= maxReask; attempt++) {
            walk = walk(order, date, matrix, poiById, false, Set.of());
            if (walk.violations.isEmpty()) {
                return finish(date, walk, rearranged, List.of(), List.of(), poiById);
            }
            if (attempt < maxReask) {
                log.info("簇 {} 装配发现 {} 项违例，带原因局部重问该簇：{}",
                        cluster.getClusterSeq(), walk.violations.size(), walk.violations);
                rearranged = clusterDayArranger.arrange(cluster, background, window, weather.get(),
                        reaskInstruction(date, walk.violations));
                order = new ArrayList<>(rearranged.getOrderedPoiIds());
            }
        }

        // ② 重问耗尽（或单点簇）：最终装配——不可修复违例降级/记提示；收尾过晚循环裁尾入替补
        Set<Long> tailDropped = new LinkedHashSet<>();
        List<String> tailNotes = new ArrayList<>();
        while (true) {
            walk = walk(order, date, matrix, poiById, true, tailDropped);
            if (!walk.overLatestEnd || walk.stops.size() <= 1) {
                break;
            }
            Long lastId = walk.stops.get(walk.stops.size() - 1).poiId();
            tailDropped.add(lastId);
            tailNotes.add("「" + poiById.get(lastId).getName() + "」当日收尾将超过建议时间 "
                    + fmt(toMinute(config.getLatestEndTime())) + "，已移入当日替补");
            log.info("簇 {} 收尾过晚，末站「{}」移入当日替补", cluster.getClusterSeq(), poiById.get(lastId).getName());
        }
        if (walk.stops.isEmpty()) {
            throw new BizException(ResultCode.PLAN_INFEASIBLE,
                    "簇 " + cluster.getClusterSeq() + " 在 " + date + " 无可排景点（"
                            + walk.demotions.stream().map(Demotion::reason)
                            .collect(Collectors.joining("；")) + "）");
        }
        if (walk.overLatestEnd) {
            walk.notes.add("当日预计 " + fmt(walk.stops.get(walk.stops.size() - 1).departMinute)
                    + " 结束，晚于建议收尾时间 " + fmt(toMinute(config.getLatestEndTime()))
                    + "（仅剩 1 站无法继续压缩，保留并提示）");
        }
        return finish(date, walk, rearranged, List.copyOf(tailDropped), tailNotes, poiById);
    }

    /**
     * 单次装配遍历（时刻用「当日分钟数」int 运算，避免跨午夜 LocalTime 回绕）：
     * 段间通勤 → 等开门 → 夜景等日落 → 游玩×buffer → 关门/午餐/收尾校验。
     *
     * @param finalMode true = 最终装配：可重排违例改为降级（移入替补）或记提示；
     *                  false = 校验模式：收集违例供局部重问
     * @param excluded  已裁尾剔除的 poiId（仅最终装配的收尾循环使用）
     */
    private DayWalk walk(List<Long> order, LocalDate date, CommuteMatrixOutput matrix,
                         Map<Long, PoiCandidate> poiById, boolean finalMode, Set<Long> excluded) {
        DayWalk walk = new DayWalk();
        int cursor = toMinute(config.getDayStartTime());
        int latestEnd = toMinute(config.getLatestEndTime());
        Long prevId = null;
        for (Long poiId : order) {
            if (excluded.contains(poiId)) {
                continue;
            }
            PoiCandidate poi = poiById.get(poiId);
            if (poi == null) {
                throw new IllegalStateException("日内编排结果包含簇外 poiId=" + poiId + "（3.7 校验应已拦截，属上游 bug）");
            }
            // ① 当日确定闭馆：重排无解，移除并记提示（闭馆日不能作替补）
            List<String> windows = OpenHoursDay.windowsOf(poi.getOpenHours(), date.getDayOfWeek());
            if (windows != null && windows.isEmpty()) {
                walk.demotions.add(new Demotion(poiId, poi.getName(),
                        "当日（" + Weekdays.label(date) + "）确定闭馆，已从当日行程移除", false));
                continue;
            }
            List<int[]> slots = parseWindows(windows, poi);

            // ② 段间通勤（首站从出发时刻起算、通勤记 0——酒店位置规划期未知，§6.3 保留决策）
            int commuteMin = 0;
            Integer commutePrev = 0;
            if (prevId != null) {
                long seconds = matrixSeconds(matrix, prevId, poiId);
                if (seconds < 0) {
                    commutePrev = null;
                    String msg = "「" + poiById.get(prevId).getName() + "」→「" + poi.getName() + "」通勤数据缺失";
                    if (finalMode) {
                        walk.notes.add(msg + "，该段未计入通勤合计");
                    } else {
                        walk.violations.add(msg + "，请调整顺序避免二者相邻");
                    }
                } else {
                    commuteMin = (int) Math.round(seconds / 60.0);
                    commutePrev = commuteMin;
                }
            }
            int arrive = cursor + commuteMin;

            // ③ 开放时段对齐：等开门计入 wait（open_hours 未知 = 24h 开放，§6.4）
            int start = arrive;
            int waitMin = 0;
            Integer slotClose = null;
            if (slots != null) {
                int[] slot = null;
                for (int[] w : slots) {
                    if (arrive < w[1]) {
                        slot = w;
                        break;
                    }
                }
                if (slot == null) {
                    if (finalMode) {
                        walk.demotions.add(new Demotion(poiId, poi.getName(),
                                "预计 " + fmt(arrive) + " 到达，已错过当日开放时段，移入当日替补", true));
                        continue;
                    }
                    walk.violations.add("「" + poi.getName() + "」预计 " + fmt(arrive)
                            + " 到达，已错过当日全部开放时段，请将其安排到更早游览");
                    // 校验模式下按无窗口约束继续推进，保证其余站点时刻仍可计算
                } else {
                    slotClose = slot[1];
                    if (arrive < slot[0]) {
                        waitMin = slot[0] - arrive;
                        start = slot[0];
                    }
                }
            }

            // ④ 夜景装配校验（3.9.2）：日落后（配置近似时刻）开始
            if (poi.getTags() != null && poi.getTags().contains(PoiTagVocab.NIGHT_VIEW)) {
                int nightEarliest = toMinute(config.getNightViewEarliest());
                if (start < nightEarliest) {
                    int nightWait = nightEarliest - start;
                    if (nightWait > config.getMaxNightViewWaitMinutes()) {
                        if (finalMode) {
                            walk.notes.add("夜景景点「" + poi.getName() + "」到达偏早，已等待至 "
                                    + fmt(nightEarliest) + "（日落近似时刻）后开始");
                            waitMin += nightWait;
                            start = nightEarliest;
                        } else {
                            walk.violations.add("夜景景点「" + poi.getName() + "」预计 " + fmt(start)
                                    + " 即可开始游览，明显早于日落时段，请将其调整到游览顺序末尾");
                        }
                    } else {
                        waitMin += nightWait;
                        start = nightEarliest;
                    }
                }
            }

            // ⑤ 游玩时长 ×1.2 buffer（缺失按 category 默认时长表补齐，任务 2.2.1 下游契约）
            int playMinutes = playMinutes(poi);
            int depart = start + playMinutes;

            // ⑥ 关门校验：预计游完不得晚于所在开放时段关门
            if (slotClose != null && depart > slotClose) {
                if (finalMode) {
                    walk.demotions.add(new Demotion(poiId, poi.getName(),
                            "按建议时长游完将超过当日关门时间 " + fmt(slotClose) + "，移入当日替补", true));
                    continue;
                }
                walk.violations.add("「" + poi.getName() + "」预计 " + fmt(depart)
                        + " 才能游完，超过当日关门时间 " + fmt(slotClose) + "，请将其安排到更早游览");
            }

            // ⑦ 午餐软规则：游玩开始时刻落在午餐窗口内且重叠超阈值才判"明显占用正餐时间"
            //   （上午长时长景点跨过正午不误伤；§6.4 软规则，通勤可跨午餐）
            int lunchStart = toMinute(config.getLunchStart());
            int lunchEnd = toMinute(config.getLunchEnd());
            int lunchOverlap = overlapMinutes(start, depart, lunchStart, lunchEnd);
            if (start >= lunchStart && start < lunchEnd
                    && lunchOverlap >= config.getLunchMaxPlayOverlapMinutes()) {
                String msg = "「" + poi.getName() + "」游玩时段 " + fmt(start) + "~" + fmt(depart)
                        + " 从午餐时段（" + fmt(lunchStart) + "~" + fmt(lunchEnd)
                        + "）内开始且重叠 " + lunchOverlap + " 分钟";
                if (finalMode) {
                    walk.notes.add(msg + "，明显占用正餐时间（软规则，保留并提示）");
                } else {
                    walk.violations.add(msg + "，明显占用正餐时间，请调整顺序错开");
                }
            }

            walk.stops.add(new WalkStop(poiId, poi.getName(), arrive, depart, playMinutes, commutePrev, waitMin));
            cursor = depart;
            prevId = poiId;
        }
        if (!walk.stops.isEmpty()) {
            WalkStop last = walk.stops.get(walk.stops.size() - 1);
            walk.overLatestEnd = last.departMinute > latestEnd;
            if (walk.overLatestEnd && !finalMode) {
                walk.violations.add("当日预计 " + fmt(last.departMinute) + " 结束，晚于建议收尾时间 "
                        + fmt(latestEnd) + "，请压缩节奏（如把长时长景点前移）");
            }
        }
        return walk;
    }

    /** 装配结果 → State 载体（含替补清单与提示汇总） */
    private DayAssembly finish(LocalDate date, DayWalk walk, DayArrangeResult rearranged,
                               List<Long> tailSubstitutes, List<String> tailNotes,
                               Map<Long, PoiCandidate> poiById) {
        List<Long> substitutes = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (Demotion d : walk.demotions) {
            notes.add("「" + d.name() + "」" + d.reason());
            if (d.substitute()) {
                substitutes.add(d.poiId());
            }
        }
        substitutes.addAll(tailSubstitutes);
        notes.addAll(tailNotes);
        notes.addAll(walk.notes);

        List<ItineraryTimeline.Stop> stops = new ArrayList<>();
        for (int i = 0; i < walk.stops.size(); i++) {
            WalkStop s = walk.stops.get(i);
            stops.add(ItineraryTimeline.Stop.builder()
                    .seq(i + 1)
                    .poiId(s.poiId())
                    .poiName(s.poiName())
                    .arriveTime(toLocalTime(s.arriveMinute()))
                    .departTime(toLocalTime(s.departMinute()))
                    .playDurationMinutes(s.playMinutes())
                    .commutePrevMinutes(s.commutePrevMinutes())
                    .waitMinutes(s.waitMinutes())
                    .build());
        }
        int totalCommute = stops.stream()
                .map(ItineraryTimeline.Stop::getCommutePrevMinutes)
                .filter(Objects::nonNull)
                .mapToInt(Integer::intValue)
                .sum();
        ItineraryTimeline.DayTimeline day = ItineraryTimeline.DayTimeline.builder()
                .date(date)
                .areaSummary(areaSummary(stops, poiById))
                .totalCommuteMinutes(totalCommute)
                .substitutePoiIds(List.copyOf(substitutes))
                .stops(List.copyOf(stops))
                .violations(List.copyOf(notes))
                .build();
        return new DayAssembly(day, rearranged);
    }

    /** 局部重问指令：日期已定稿只调顺序 + 装配违例清单 */
    private String reaskInstruction(LocalDate date, List<String> violations) {
        StringBuilder sb = new StringBuilder();
        sb.append("本簇已确定为 ").append(date).append("（").append(Weekdays.label(date))
                .append("）出行，日期不可更改；请只调整簇内游览顺序（orderedPoiIds），candidateDates 照常输出。\n")
                .append("时间线装配在你的上一版顺序下发现以下违例，请逐项修复：\n");
        for (int i = 0; i < violations.size(); i++) {
            sb.append(i + 1).append(". ").append(violations.get(i)).append('\n');
        }
        return sb.toString();
    }

    // ===================== 确定性计算小件 =====================

    /** 游玩占用 = suggest_duration（缺失按 category 默认表补齐）× buffer，向上取整 */
    private int playMinutes(PoiCandidate poi) {
        Integer duration = poi.getSuggestDuration();
        if (duration == null) {
            duration = config.getCategoryDurationMinutes()
                    .getOrDefault(poi.getCategory(), config.getDefaultDurationMinutes());
        }
        return (int) Math.ceil(duration * config.getBufferFactor());
    }

    /** 矩阵取段（秒）；矩阵缺失/ID 不在行列/数据缺失对 → -1 */
    private static long matrixSeconds(CommuteMatrixOutput matrix, Long fromId, Long toId) {
        if (matrix == null || matrix.getPoiIds() == null || matrix.getDurationsSeconds() == null) {
            return -1;
        }
        int i = matrix.getPoiIds().indexOf(fromId);
        int j = matrix.getPoiIds().indexOf(toId);
        if (i < 0 || j < 0) {
            return -1;
        }
        return matrix.getDurationsSeconds()[i][j];
    }

    /** "HH:mm-HH:mm" 时段解析为当日分钟数对；解析失败按未知（null）防御（入库校验已保证格式） */
    private static List<int[]> parseWindows(List<String> windows, PoiCandidate poi) {
        if (windows == null) {
            return null;
        }
        List<int[]> slots = new ArrayList<>(windows.size());
        for (String w : windows) {
            try {
                String[] parts = w.split("-");
                slots.add(new int[]{toMinute(LocalTime.parse(parts[0].trim())),
                        toMinute(LocalTime.parse(parts[1].trim()))});
            } catch (RuntimeException e) {
                log.warn("open_hours 时段解析失败（按 24h 开放防御处理）：poi={}，窗口={}", poi.getId(), w);
                return null;
            }
        }
        return slots;
    }

    /** 当日区域一句话：站内众数行政区（并列取先到站），确定性推导；全部缺失返回 null */
    private static String areaSummary(List<ItineraryTimeline.Stop> stops, Map<Long, PoiCandidate> poiById) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ItineraryTimeline.Stop stop : stops) {
            String district = poiById.get(stop.getPoiId()).getDistrict();
            if (district != null && !district.isBlank()) {
                counts.merge(district, 1, Integer::sum);
            }
        }
        return counts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null);
    }

    private static int overlapMinutes(int start, int end, int winStart, int winEnd) {
        int s = Math.max(start, winStart);
        int e = Math.min(end, winEnd);
        return Math.max(0, e - s);
    }

    private static int toMinute(LocalTime time) {
        return time.getHour() * 60 + time.getMinute();
    }

    /** 当日分钟数 → LocalTime（跨午夜按回绕显示；该场景已被收尾校验拦截/提示） */
    private static LocalTime toLocalTime(int minuteOfDay) {
        return LocalTime.ofSecondOfDay(Math.floorMod(minuteOfDay, 24 * 60) * 60L);
    }

    private static String fmt(int minuteOfDay) {
        return toLocalTime(minuteOfDay).toString();
    }

    // ===================== 内部载体 =====================

    /** 装配中的站（时刻为当日分钟数，落 State 时转 LocalTime） */
    private record WalkStop(Long poiId, String poiName, int arriveMinute, int departMinute,
                            int playMinutes, Integer commutePrevMinutes, int waitMinutes) {
    }

    /** 降级记录：substitute=true 移入当日替补（当日开放但未排入）；false 仅移除并记提示（如当日闭馆） */
    private record Demotion(Long poiId, String name, String reason, boolean substitute) {
    }

    /** 单日装配产物：State 载体 + 局部重问产生的新编排（未重问为 null） */
    private record DayAssembly(ItineraryTimeline.DayTimeline day, DayArrangeResult rearranged) {
    }

    /** 单次装配遍历结果（内部载体） */
    private static final class DayWalk {
        private final List<WalkStop> stops = new ArrayList<>();
        private final List<Demotion> demotions = new ArrayList<>();
        private final List<String> notes = new ArrayList<>();
        private final List<String> violations = new ArrayList<>();
        private boolean overLatestEnd;
    }

    /** 行程窗口天气懒加载：仅在需要局部重问时才调天气工具（Redis 缓存兜底） */
    private final class LazyWeather implements Supplier<Map<String, DailyWeather>> {
        private final BackgroundSchema background;
        private Map<String, DailyWeather> cache;

        private LazyWeather(BackgroundSchema background) {
            this.background = background;
        }

        @Override
        public Map<String, DailyWeather> get() {
            if (cache == null) {
                cache = clusterDayArranger.queryWindowWeather(background);
            }
            return cache;
        }
    }

    // ===================== State 读取（兼容引擎反序列化形态） =====================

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

    /** 读日内编排结果：元素必须逐个为 DayArrangeResult */
    private List<DayArrangeResult> readDayArrange(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.DAY_ARRANGE);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof List<?> list) {
            List<DayArrangeResult> results = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof DayArrangeResult result)) {
                    log.warn("day_arrange 元素非 DayArrangeResult 形态（{}），按缺失处理",
                            item == null ? "null" : item.getClass().getName());
                    return null;
                }
                results.add(result);
            }
            return results;
        }
        log.warn("day_arrange 非 List 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 读日期映射：兼容引擎反序列化可能给出的 Map 形态 */
    private DateMapping readDateMapping(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.DATE_MAPPING);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof DateMapping mapping) {
            return mapping;
        }
        log.warn("date_mapping 非 DateMapping 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }
}
