package com.tripmap.graph.state;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 背景完备性与取值校验的确定性规则（任务 3.4.1，设计说明书 §12）。
 *
 * <p>职责边界：本类只做<b>纯函数</b>判定，不调 LLM、不查库。背景「够不够用」由这里的
 * 代码决定，LLM 的抽取结果与追问文案不参与裁决（AGENTS.md：正确性由代码保证）。</p>
 */
public final class BackgroundRules {

    /** 预算下限（元）：低于此值基本无法成行，判定为无效并追问 */
    public static final BigDecimal BUDGET_MIN = new BigDecimal("100");

    /** 预算上限（元）：明显超出短途规划合理区间，判定为无效并追问 */
    public static final BigDecimal BUDGET_MAX = new BigDecimal("100000");

    private BackgroundRules() {
    }

    /**
     * 缺失的必填字段清单（按 {@link BackgroundField#requiredFields()} 顺序）。
     *
     * @param background 已合并的背景，可为 null（首轮尚未收集）
     */
    public static List<BackgroundField> missingRequired(BackgroundSchema background) {
        List<BackgroundField> missing = new ArrayList<>();
        for (BackgroundField field : BackgroundField.requiredFields()) {
            if (!isSatisfied(field, background, LocalDate.now())) {
                missing.add(field);
            }
        }
        return missing;
    }

    /** 指定「今天」的缺失清单版本（测试与跨时区复现用） */
    public static List<BackgroundField> missingRequired(BackgroundSchema background, LocalDate today) {
        List<BackgroundField> missing = new ArrayList<>();
        for (BackgroundField field : BackgroundField.requiredFields()) {
            if (!isSatisfied(field, background, today)) {
                missing.add(field);
            }
        }
        return missing;
    }

    /** 背景是否已完备（全部必填字段均已确认且合法） */
    public static boolean isComplete(BackgroundSchema background) {
        return missingRequired(background).isEmpty();
    }

    /** 单个字段是否已满足（必填字段的完备判定口径集中在此，勿在节点内另写一套） */
    public static boolean isSatisfied(BackgroundField field, BackgroundSchema background, LocalDate today) {
        if (background == null) {
            return false;
        }
        return switch (field) {
            case PEOPLE -> peopleKnown(background);
            case DATE_RANGE -> dateRangeValid(background, today);
            case CITY -> background.getCity() != null && !background.getCity().isBlank();
            case BUDGET -> budgetValid(background.getBudget());
            // 非必填字段永不构成缺失
            case PREFERENCES, MUST_VISIT -> true;
        };
    }

    /** 人员构成是否已知：任一类非空、各类非负、合计 ≥ 1（未提及的类别按 0 计） */
    public static boolean peopleKnown(BackgroundSchema background) {
        if (background == null) {
            return false;
        }
        Integer adults = background.getAdults();
        Integer children = background.getChildren();
        Integer elders = background.getElders();
        if (adults == null && children == null && elders == null) {
            return false;
        }
        int total = nz(adults) + nz(children) + nz(elders);
        return total >= 1 && nz(adults) >= 0 && nz(children) >= 0 && nz(elders) >= 0;
    }

    /** 总人数（未提及的类别按 0 计），人员构成未知时返回 0 */
    public static int totalPeople(BackgroundSchema background) {
        if (background == null) {
            return 0;
        }
        return nz(background.getAdults()) + nz(background.getChildren()) + nz(background.getElders());
    }

    /** 日期区间是否合法：两端齐全、返程不早于出发、出发不早于今天 */
    public static boolean dateRangeValid(BackgroundSchema background, LocalDate today) {
        if (background == null || background.getStartDate() == null || background.getEndDate() == null) {
            return false;
        }
        LocalDate start = background.getStartDate();
        LocalDate end = background.getEndDate();
        return !end.isBefore(start) && !start.isBefore(today);
    }

    /** 行程天数（含首尾），日期不完整时返回 0 */
    public static int dayCount(BackgroundSchema background) {
        if (background == null || background.getStartDate() == null || background.getEndDate() == null) {
            return 0;
        }
        if (background.getEndDate().isBefore(background.getStartDate())) {
            return 0;
        }
        return (int) ChronoUnit.DAYS.between(background.getStartDate(), background.getEndDate()) + 1;
    }

    /** 预算是否合法：[{@link #BUDGET_MIN}, {@link #BUDGET_MAX}] 闭区间 */
    public static boolean budgetValid(BigDecimal budget) {
        return budget != null
                && budget.compareTo(BUDGET_MIN) >= 0
                && budget.compareTo(BUDGET_MAX) <= 0;
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }
}
