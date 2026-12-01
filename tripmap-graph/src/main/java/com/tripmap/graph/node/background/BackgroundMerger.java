package com.tripmap.graph.node.background;

import com.tripmap.graph.node.intent.IntentCheckConfig;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 背景增量合并 + 代码侧合法性校验（任务 3.4.2）。
 *
 * <p>合并语义（设计说明书 §12「多轮追问增量补全」）：</p>
 * <ol>
 *   <li><b>null 即沿用</b>：抽取结果里为 null 的字段保持已收集值，支持用户只补一项；</li>
 *   <li><b>非空即覆盖</b>：用户明确给出/改口时以本轮为准（"改成五一去""预算八千"）；</li>
 *   <li><b>非法即丢弃</b>：代码校验不通过的值一律不写入（日期已过、区间倒置、预算越界、
 *       城市不在白名单、人数非法），并记一条中文说明供追问文案使用——LLM 说什么不算数；</li>
 *   <li><b>偏好与必去景点累积</b>：非必填项按去重并集保留，用户补充不清空历史。</li>
 * </ol>
 */
public final class BackgroundMerger {

    /** 偏好最多保留条数（防 prompt 膨胀） */
    private static final int MAX_PREFERENCES = 5;

    /** 必去景点最多保留条数 */
    private static final int MAX_MUST_VISIT = 10;

    private BackgroundMerger() {
    }

    /**
     * 合并结果：合并后的背景 + 本轮被代码丢弃的抽取值说明（可能为空）。
     *
     * @param background 合并后的完整背景（永不为 null）
     * @param notes      丢弃原因说明，供 {@link BackgroundReplies#compose} 拼追问
     */
    public record MergeResult(BackgroundSchema background, List<String> notes) {
    }

    /**
     * 执行合并与校验。
     *
     * @param existing   已收集的背景（首轮为 null）
     * @param extraction 本轮 LLM 抽取结果
     * @param today      判定「日期是否已过」的基准日（单测固定时钟用）
     * @param cityConfig 城市白名单配置（目的地白名单归代码管）
     */
    public static MergeResult merge(BackgroundSchema existing,
                                    BackgroundExtraction extraction,
                                    LocalDate today,
                                    IntentCheckConfig cityConfig) {
        BackgroundSchema base = existing == null ? new BackgroundSchema() : existing;
        BackgroundSchema.BackgroundSchemaBuilder builder = base.toBuilder();
        List<String> notes = new ArrayList<>();

        mergePeople(builder, base, extraction, notes);
        mergeDates(builder, base, extraction, today, notes);
        mergeCity(builder, extraction, cityConfig, notes);
        mergeBudget(builder, extraction, notes);
        mergeNonRequired(builder, base, extraction);

        BackgroundSchema merged = builder.build();
        // 兜底自检：合并后仍不合法（理论上已被上面拦住）则清空该字段，宁可追问不可带脏值进后续节点
        if (!BackgroundRules.peopleKnown(merged)
                && (merged.getAdults() != null || merged.getChildren() != null || merged.getElders() != null)) {
            builder.adults(null).children(null).elders(null);
            merged = builder.build();
            notes.add("人数没太看明白，麻烦再确认一下几位出行");
        }
        return new MergeResult(merged, notes);
    }

    // ===================== 各字段合并 =====================

    /** 人员构成：本轮给出的类别逐个覆盖，其余沿用；合计 ≥ 1 才算有效 */
    private static void mergePeople(BackgroundSchema.BackgroundSchemaBuilder builder,
                                    BackgroundSchema base,
                                    BackgroundExtraction extraction,
                                    List<String> notes) {
        boolean mentioned = extraction.getAdults() != null
                || extraction.getChildren() != null
                || extraction.getElders() != null;
        if (!mentioned) {
            return;
        }
        builder.adults(extraction.getAdults() != null ? extraction.getAdults() : base.getAdults());
        builder.children(extraction.getChildren() != null ? extraction.getChildren() : base.getChildren());
        builder.elders(extraction.getElders() != null ? extraction.getElders() : base.getElders());

        BackgroundSchema probe = builder.build();
        boolean negative = hasNegative(probe.getAdults()) || hasNegative(probe.getChildren()) || hasNegative(probe.getElders());
        if (negative || BackgroundRules.totalPeople(probe) < 1) {
            builder.adults(null).children(null).elders(null);
            notes.add("人数没太看明白，麻烦再确认一下几位出行");
        }
    }

    /**
     * 出行日期：必须成对且具体（"三天"这类只给天数的输入由 LLM 输出 null，此处沿用旧值）。
     *
     * <p>本轮明确提到某一端但解析失败时，该端<b>不复用</b>旧值（避免新出发日配旧返程日），
     * 成对校验失败后一并清空并追问。</p>
     */
    private static void mergeDates(BackgroundSchema.BackgroundSchemaBuilder builder,
                                   BackgroundSchema base,
                                   BackgroundExtraction extraction,
                                   LocalDate today,
                                   List<String> notes) {
        boolean startMentioned = hasText(extraction.getStartDate());
        boolean endMentioned = hasText(extraction.getEndDate());
        if (!startMentioned && !endMentioned) {
            return;
        }

        LocalDate parsedStart = parseDate(extraction.getStartDate(), "出发日", notes);
        LocalDate parsedEnd = parseDate(extraction.getEndDate(), "返程日", notes);

        LocalDate mergedStart = parsedStart != null ? parsedStart
                : (startMentioned ? null : base.getStartDate());
        LocalDate mergedEnd = parsedEnd != null ? parsedEnd
                : (endMentioned ? null : base.getEndDate());

        builder.startDate(mergedStart).endDate(mergedEnd);

        if (mergedStart == null || mergedEnd == null) {
            builder.startDate(null).endDate(null);
            notes.add("出行日期还没定下来（需要具体的出发日和返程日）");
            return;
        }
        if (mergedEnd.isBefore(mergedStart)) {
            builder.startDate(null).endDate(null);
            notes.add("返程日期早于出发日期，麻烦重新确认一下");
            return;
        }
        if (mergedStart.isBefore(today)) {
            builder.startDate(null).endDate(null);
            notes.add("出发日期已经过去了，麻烦重新给个日期");
        }
    }

    /** 目的地：白名单外一律不写入（追问引导回支持城市，不硬拒绝——意图节点已在首轮把关） */
    private static void mergeCity(BackgroundSchema.BackgroundSchemaBuilder builder,
                                  BackgroundExtraction extraction,
                                  IntentCheckConfig cityConfig,
                                  List<String> notes) {
        String city = extraction.getCity();
        if (city == null || city.isBlank()) {
            return;
        }
        String display = normalizeCityName(city);
        if (cityConfig.isSupported(display)) {
            builder.city(display);
        } else {
            builder.city(null);
            notes.add("目前仅支持 " + String.join("、", cityConfig.getSupportedCities())
                    + "（" + display + " 暂时排不了）");
        }
    }

    /** 预算：越界不写入，追问重述（文案明示总额口径） */
    private static void mergeBudget(BackgroundSchema.BackgroundSchemaBuilder builder,
                                    BackgroundExtraction extraction,
                                    List<String> notes) {
        if (extraction.getBudget() == null) {
            return;
        }
        if (BackgroundRules.budgetValid(extraction.getBudget())) {
            builder.budget(extraction.getBudget());
        } else {
            builder.budget(null);
            notes.add("预算需在 " + BackgroundRules.BUDGET_MIN.toPlainString() + "~"
                    + BackgroundRules.BUDGET_MAX.toPlainString() + " 元之间（总额，不含大交通与酒店）");
        }
    }

    /** 非必填项：偏好与必去景点按去重并集累积 */
    private static void mergeNonRequired(BackgroundSchema.BackgroundSchemaBuilder builder,
                                         BackgroundSchema base,
                                         BackgroundExtraction extraction) {
        List<String> preferences = union(base.getPreferences(), extraction.getPreferences(), MAX_PREFERENCES);
        if (preferences != null) {
            builder.preferences(preferences);
        }
        List<String> mustVisit = union(base.getMustVisitSpots(), extraction.getMustVisitSpots(), MAX_MUST_VISIT);
        if (mustVisit != null) {
            builder.mustVisitSpots(mustVisit);
        }
    }

    // ===================== 工具方法 =====================

    /** 城市展示名归一：去空白、去尾部"市"（保留大小写，英文输入显示为原样） */
    static String normalizeCityName(String city) {
        String c = city.trim();
        if (c.endsWith("市")) {
            c = c.substring(0, c.length() - 1);
        }
        return c;
    }

    private static LocalDate parseDate(String text, String label, List<String> notes) {
        if (!hasText(text)) {
            return null;
        }
        try {
            return LocalDate.parse(text.trim());
        } catch (DateTimeParseException e) {
            notes.add(label + "没识别出来（请给具体日期，如 12月5日）");
            return null;
        }
    }

    private static List<String> union(List<String> oldValues, List<String> newValues, int max) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        addAll(set, oldValues);
        addAll(set, newValues);
        if (set.isEmpty()) {
            return null;
        }
        List<String> result = new ArrayList<>();
        for (String v : set) {
            if (result.size() >= max) {
                break;
            }
            result.add(v);
        }
        return result;
    }

    private static void addAll(LinkedHashSet<String> set, List<String> values) {
        if (values == null) {
            return;
        }
        for (String v : values) {
            if (hasText(v)) {
                set.add(v.trim());
            }
        }
    }

    private static boolean hasNegative(Integer value) {
        return value != null && value < 0;
    }

    private static boolean hasText(String text) {
        return text != null && !text.isBlank();
    }
}
