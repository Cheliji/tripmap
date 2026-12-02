package com.tripmap.graph.node.arrange;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.DayArrangeResult;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.DayCluster;
import com.tripmap.tool.weather.dto.DailyWeather;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * 日内编排节点（任务 3.7，设计说明书 v1.5 §6.3 两阶段编排链第一阶段）。
 *
 * <p><b>职责</b>：读 State（背景 + 聚类结果）→ 查一次窗口天气（全簇共享）→
 * k 路并发调 {@link ClusterDayArranger} 逐簇编排 → 按 clusterSeq 升序写
 * {@link StateKeys#DAY_ARRANGE}。单簇编排的全部细节（通勤矩阵、prompt 组装、
 * 结构化 LLM、ID 回库 + 全覆盖 + 日期窗口三重校验重问环）收敛在
 * {@link ClusterDayArranger}——时间线组装节点（3.9.1）局部重问该簇时复用同一实现。</p>
 *
 * <p><b>输出</b>：{@link StateKeys#DAY_ARRANGE}（按 clusterSeq 升序的
 * {@link DayArrangeResult} 列表，簇编号无日期语义）、{@link StateKeys#NEXT_NODE}
 * （→ {@link #NEXT_DATE_ARRANGE}，日期由 3.8 日期编排节点统一落实）。</p>
 */
public class DayArrangeNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(DayArrangeNode.class);

    /** 成功后的去向：日期编排节点（3.8 落地，图装配时注册同名节点） */
    public static final String NEXT_DATE_ARRANGE = "date_arrange";

    private final ClusterDayArranger clusterDayArranger;

    public DayArrangeNode(ClusterDayArranger clusterDayArranger) {
        this.clusterDayArranger = clusterDayArranger;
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
        Map<String, DailyWeather> weatherByDate = clusterDayArranger.queryWindowWeather(background);
        log.info("日内编排开始：{} 个簇并发，窗口={}~{}（{} 天），通勤方式={}",
                clusters.getClusters().size(), window.get(0), window.get(window.size() - 1),
                dayCount, clusterDayArranger.commuteMode().getLabel());

        List<DayArrangeResult> results = arrangeAllClusters(clusters.getClusters(), background, window, weatherByDate);
        results.sort(java.util.Comparator.comparing(DayArrangeResult::getClusterSeq));
        log.info("日内编排结束：{} 条簇内编排就绪，路由 → {}", results.size(), NEXT_DATE_ARRANGE);

        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.DAY_ARRANGE, results);
        update.put(StateKeys.NEXT_NODE, NEXT_DATE_ARRANGE);
        return update;
    }

    // ===================== 并发编排 =====================

    /** k 路并发：每簇一个任务；单簇失败即整体失败（3.7.2 不做降级兜底） */
    private List<DayArrangeResult> arrangeAllClusters(List<DayCluster> dayClusters,
                                                      BackgroundSchema background,
                                                      List<LocalDate> window,
                                                      Map<String, DailyWeather> weatherByDate) {
        ExecutorService pool = Executors.newFixedThreadPool(dayClusters.size(), namedDaemonFactory("day-arrange-"));
        try {
            List<CompletableFuture<DayArrangeResult>> futures = dayClusters.stream()
                    .map(cluster -> CompletableFuture.supplyAsync(
                            () -> clusterDayArranger.arrange(cluster, background, window, weatherByDate), pool))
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

    private static ThreadFactory namedDaemonFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + seq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }
}
