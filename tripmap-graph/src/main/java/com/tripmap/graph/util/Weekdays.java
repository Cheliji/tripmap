package com.tripmap.graph.util;

import java.time.DayOfWeek;
import java.time.LocalDate;

/**
 * 星期中文标签工具（graph 模块共用）。
 *
 * <p>prompt 素材（日内编排/日期编排）与装配文案（时间线组装）需要同一口径的
 * 「周一~周日」标签，收敛在此避免各节点各写一套 switch。</p>
 */
public final class Weekdays {

    private Weekdays() {
    }

    /** 日期 → 中文星期标签（周一~周日） */
    public static String label(LocalDate date) {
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
}
