package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * 时间线组装成品（任务 3.9.1 定稿，设计说明书 §6.4）。
 *
 * <p>State key：{@link StateKeys#TIMELINE}。确定性代码由
 * {@code day_arrange + date_mapping} 装配（出发时刻 + 游玩时长×1.2 buffer +
 * 段间通勤 + 午餐时段软规则），是攻略生成、评测（硬校验 #2/#3/#4）、前端结果页
 * 的共同消费对象，字段与库表 itinerary_day / itinerary_day_poi 对齐
 * （持久化在 3.12 联调时落地）。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ItineraryTimeline {

    /** 逐日时间表（按日期升序，daySeq = 出行第 N 天） */
    private List<DayTimeline> days;

    /** 单日时间表 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DayTimeline {

        /** 第几天（1 起，按日期升序） */
        private Integer daySeq;

        /** 日期 */
        private LocalDate date;

        /** 当日区域一句话（确定性推导：站内众数行政区，如"西湖区"；全部缺失为 null），对应 itinerary_day.area_summary */
        private String areaSummary;

        /** 当日通勤合计（分钟，硬校验 #4 通勤占比分母；缺失段不计入） */
        private Integer totalCommuteMinutes;

        /**
         * 当日替补景点 ID（§6.4 每簇 1~2 个替补的落点）：装配降级产生——
         * 当日开放但因容量/时段装不进主时间线的点（收尾过晚裁尾、到达错过开放时段等），
         * 应对闭馆/约满/天气时可直接换入；当日确定闭馆的点不作替补（仅记提示）。
         */
        private List<Long> substitutePoiIds;

        /** 日内有序站点（顺序即游览顺序，对应 itinerary_day_poi） */
        private List<Stop> stops;

        /** 装配提示/残留软违例（降级原因、缺失通勤、午餐压占等；评测与人工 review 素材） */
        private List<String> violations;
    }

    /** 日内站点（对应 itinerary_day_poi 行） */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Stop {

        /** 访问顺序（1 起） */
        private Integer seq;

        /** POI ID */
        private Long poiId;

        /** 名称快照 */
        private String poiName;

        /** 预计到达时刻（含段间通勤，不含等开门） */
        private LocalTime arriveTime;

        /** 预计离开时刻（= 到达 + 等开门 + 游玩×1.2） */
        private LocalTime departTime;

        /** 含 1.2 倍缓冲的游玩占用（分钟） */
        private Integer playDurationMinutes;

        /** 与上一站通勤分钟数，首站为 0；null = 通勤数据缺失（该段不计入合计） */
        private Integer commutePrevMinutes;

        /** 等开门/等日落耗时（分钟，§6.3 等待计入耗时） */
        private Integer waitMinutes;
    }
}
