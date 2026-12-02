package com.tripmap.graph.eval;

import lombok.Builder;
import lombok.Getter;

import java.math.BigDecimal;

/**
 * 评测配置（任务 3.11，设计说明书 §7）。
 *
 * <p>阈值与估算参数集中于此（graph 模块零 Spring，装配层从 application.yml 注入，
 * 接线在 3.12 落地；与 {@code TimelineConfig} 同款模式）。默认值即 MVP 口径：
 * 相邻通勤 ≤ 40 分钟、当日通勤占比 ≤ 30%（§1.3 成功标准，"阈值可调"）、
 * 全局回退重试上限 3 次（§7.3）。</p>
 */
@Getter
@Builder
public class EvalConfig {

    /** 相邻两点通勤上限（分钟，§7.1 #4 / §1.3） */
    private final int maxAdjacentCommuteMinutes;

    /** 当日通勤占比上限（0~1，§7.1 #4 / §1.3：≤30%） */
    private final double maxCommuteRatio;

    /** 每人每日餐饮估算定额（元，§7.1 #1 餐饮估算口径） */
    private final BigDecimal mealCostPerPersonPerDay;

    /** 每人每分钟市内交通估算成本（元，§7.1 #1 交通估算口径；通勤分钟 × 人数 × 该值） */
    private final BigDecimal transportCostPerPersonPerMinute;

    /** 软评分达标线（1~5 分制，低于此值补一条可路由问题触发局部修复） */
    private final BigDecimal minSoftScore;

    /** 全局回退重试上限（§7.3：≤3 次，超限输出当前最优 + 未解决问题） */
    private final int maxRetries;

    /**
     * MVP 默认配置（设计说明书 §1.3 / §7.1 / §7.3 口径）。
     *
     * @return 40 分钟 / 30% / 餐饮 100 元每人每日 / 交通 0.5 元每人每分钟 / 软评分 3.0 / 重试 3 次
     */
    public static EvalConfig mvpDefault() {
        return EvalConfig.builder()
                .maxAdjacentCommuteMinutes(40)
                .maxCommuteRatio(0.30)
                .mealCostPerPersonPerDay(new BigDecimal("100"))
                .transportCostPerPersonPerMinute(new BigDecimal("0.5"))
                .minSoftScore(new BigDecimal("3.0"))
                .maxRetries(3)
                .build();
    }
}
