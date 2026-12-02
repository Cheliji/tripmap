package com.tripmap.graph.eval;

import java.math.BigDecimal;

/**
 * 预算加总估算（任务 3.11.1，设计说明书 §7.1 校验 #1）。
 *
 * <p>口径：<b>门票 + 餐饮估算 + 市内交通估算 ≤ 目的地预算</b>（预算不含大交通与酒店，§1.4）。
 * 三项均为确定性代码估算，不调 LLM：</p>
 * <ul>
 *   <li>门票：时间线站点门票加总；{@code null}=未知按 0 计并记入 {@link #unknownTicketCount}；</li>
 *   <li>餐饮：人数 × 天数 × 每人每日餐饮定额（{@link EvalConfig}）；</li>
 *   <li>市内交通：当日通勤分钟合计 × 人数 × 每人每分钟交通成本（{@link EvalConfig}）。</li>
 * </ul>
 */
public record BudgetEstimate(BigDecimal tickets,
                             BigDecimal meals,
                             BigDecimal transport,
                             BigDecimal total,
                             int unknownTicketCount) {

    /** 人读摘要（日志与问题原因文案共用） */
    public String describe(BigDecimal budget) {
        StringBuilder sb = new StringBuilder()
                .append("门票 ").append(tickets.toPlainString())
                .append(" 元 + 餐饮 ").append(meals.toPlainString())
                .append(" 元 + 市内交通 ").append(transport.toPlainString())
                .append(" 元 = 合计 ").append(total.toPlainString()).append(" 元")
                .append(" / 目的地预算 ").append(budget == null ? "未知" : budget.toPlainString()).append(" 元");
        if (unknownTicketCount > 0) {
            sb.append("（另有 ").append(unknownTicketCount).append(" 处门票未知按 0 计）");
        }
        return sb.toString();
    }
}
