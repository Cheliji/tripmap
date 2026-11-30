package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.List;

/**
 * 时间线组装成品（任务 3.6.5 定稿字段，设计说明书 §6.4）。
 *
 * <p>State key：{@link StateKeys#TIMELINE}。确定性代码由
 * {@code day_arrange + date_mapping} 装配（出发时刻 + 游玩时长×1.2 buffer +
 * 段间通勤 + 午餐时段），是攻略生成、评测（硬校验 #2/#3/#4）、前端结果页
 * 的共同消费对象，对应库表 itinerary_day / itinerary_day_poi。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ItineraryTimeline {

    /** 逐日时间表（顺序即行程日序） */
    private List<DayTimeline> days;

    /**
     * 单日时间表（占位，字段由 3.6.5 定稿）。
     *
     * <p>最终需补齐站内时刻：arrive/depart/play_duration(×1.2)/commute_prev/wait，
     * 与库表 itinerary_day_poi 对齐。</p>
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DayTimeline {

        /** 第几天（1 起） */
        private Integer daySeq;

        /** 日期 */
        private LocalDate date;

        /** 当日通勤合计（分钟，硬校验 #4 通勤占比分母） */
        private Integer totalCommuteMinutes;

        // TODO 3.6.5：补全站内时刻列表（poiId/arrive/depart/play/commute_prev/wait）
    }
}
