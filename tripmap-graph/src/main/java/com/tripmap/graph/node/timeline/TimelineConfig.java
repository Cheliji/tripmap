package com.tripmap.graph.node.timeline;

import com.tripmap.common.constant.PoiCategory;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalTime;
import java.util.Map;

/**
 * 时间线组装配置（任务 3.9，设计说明书 §6.4）。
 *
 * <p>装配口径的可调参数集中于此（graph 模块零 Spring，装配层从 application.yml
 * 注入，接线在 3.12 落地；与 {@code IntentCheckConfig} 同款模式）。默认值即
 * MVP 口径：</p>
 * <ul>
 *   <li>出发 09:00 / 收尾不晚于 21:00（避免过晚收尾）；</li>
 *   <li>游玩时长 = suggest_duration（缺失按 category 默认时长表补齐，任务 2.2.1
 *       下游契约）× 1.2 buffer；</li>
 *   <li>午餐时段 11:30~14:00 软规则：单站游玩与午餐窗口重叠 ≥ 阈值才提示重问；</li>
 *   <li>夜景类（标签「夜景」）不早于日落近似时刻开始，等日落超上限则提示重排。</li>
 * </ul>
 */
@Getter
@Builder
public class TimelineConfig {

    /** 当日出发时刻（首站计时起点；酒店位置规划期未知，首站通勤记 0，§6.3 保留决策） */
    private final LocalTime dayStartTime;

    /** 建议收尾时刻：末站离开晚于该时刻判"收尾过晚"（重排或裁尾入替补） */
    private final LocalTime latestEndTime;

    /** 游玩时长缓冲系数（§6.4：×1.2） */
    private final double bufferFactor;

    /** 建议时长缺失且分类未命中默认表时的兜底时长（分钟） */
    private final int defaultDurationMinutes;

    /** category 默认时长表（分钟，key = PoiCategory 中文标签；suggest_duration 为 NULL 时补齐） */
    private final Map<String, Integer> categoryDurationMinutes;

    /** 夜景类景点最早开始时刻（日落近似值，配置化；杭州全年日落 17:00~19:00，取保守值） */
    private final LocalTime nightViewEarliest;

    /** 等日落上限（分钟）：超过判"夜景排得过早"，触发重问（重排将该站后移） */
    private final int maxNightViewWaitMinutes;

    /** 午餐时段开始（软规则窗口） */
    private final LocalTime lunchStart;

    /** 午餐时段结束 */
    private final LocalTime lunchEnd;

    /** "明显占用正餐时间"的重叠阈值（分钟）：游玩开始时刻落在午餐窗口内且重叠达到该值才提示 */
    private final int lunchMaxPlayOverlapMinutes;

    /** 装配违例后的局部重问次数（重问耗尽进入最终装配：降级/提示，保证产出） */
    private final int maxReask;

    /**
     * MVP 默认配置（§6.4 口径）。
     *
     * @return 09:00 出发 / 21:00 收尾 / ×1.2 buffer / 分类默认时长表 / 17:30 日落近似
     */
    public static TimelineConfig mvpDefault() {
        return TimelineConfig.builder()
                .dayStartTime(LocalTime.of(9, 0))
                .latestEndTime(LocalTime.of(21, 0))
                .bufferFactor(1.2)
                .defaultDurationMinutes(90)
                .categoryDurationMinutes(Map.of(
                        PoiCategory.CULTURE.getLabel(), 120,
                        PoiCategory.SCENERY.getLabel(), 150,
                        PoiCategory.HERITAGE.getLabel(), 120,
                        PoiCategory.RELIGION.getLabel(), 90,
                        PoiCategory.PARK.getLabel(), 120,
                        PoiCategory.PLAY.getLabel(), 150,
                        PoiCategory.SQUARE.getLabel(), 60,
                        PoiCategory.BUSINESS.getLabel(), 90))
                .nightViewEarliest(LocalTime.of(17, 30))
                .maxNightViewWaitMinutes(90)
                .lunchStart(LocalTime.of(11, 30))
                .lunchEnd(LocalTime.of(14, 0))
                .lunchMaxPlayOverlapMinutes(60)
                .maxReask(1)
                .build();
    }
}
