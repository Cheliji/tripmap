package com.tripmap.tool.openhours;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * open_hours 按星期读取「开放 / 闭馆 / 未知」三态的只读工具（消费侧）。
 *
 * <p>与 {@link OpenHoursValidator}（校验侧）互补：校验保证入库结构合法，本类只做
 * 只读消费——把 {@code mon~sun} 七键映射到 {@link DayOfWeek}，供 3.5.3 闭馆日预检、
 * 3.7 日内编排 prompt、3.11.1 硬校验 #3 共用，避免各节点各写一套 JSON 解析。</p>
 *
 * <p>三态语义（设计说明书 §8.1）：整列 null/空白 = 未知；某天 null = 未知；
 * 某天 {@code []} = 确定闭馆；某天时段数组 = 确定开放。</p>
 */
public final class OpenHoursDay {

    /** 某天开放状态三态：UNKNOWN（未知，不参与时间约束）/ OPEN（开放）/ CLOSED（确定闭馆） */
    public enum Status {
        UNKNOWN, OPEN, CLOSED
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Map<DayOfWeek, String> DAY_KEYS = Map.of(
            DayOfWeek.MONDAY, "mon",
            DayOfWeek.TUESDAY, "tue",
            DayOfWeek.WEDNESDAY, "wed",
            DayOfWeek.THURSDAY, "thu",
            DayOfWeek.FRIDAY, "fri",
            DayOfWeek.SATURDAY, "sat",
            DayOfWeek.SUNDAY, "sun");

    private OpenHoursDay() {
    }

    /** {@link DayOfWeek} → open_hours 七键（mon~sun） */
    public static String keyOf(DayOfWeek day) {
        return DAY_KEYS.get(day);
    }

    /**
     * 读取某天的开放状态。
     *
     * @param openHoursJson POI 的 open_hours JSON（null/空白 = 未知）
     * @param day           星期几
     * @return UNKNOWN（未知）/ OPEN（开放）/ CLOSED（确定闭馆）；结构非法按未知防御处理
     */
    public static Status statusOf(String openHoursJson, DayOfWeek day) {
        if (openHoursJson == null || openHoursJson.isBlank()) {
            return Status.UNKNOWN;
        }
        final JsonNode root;
        try {
            root = MAPPER.readTree(openHoursJson);
        } catch (Exception e) {
            return Status.UNKNOWN; // 结构非法按未知处理（校验侧已拦截入库，此处防御）
        }
        if (root == null || !root.isObject()) {
            return Status.UNKNOWN;
        }
        JsonNode node = root.get(keyOf(day));
        if (node == null || node.isNull()) {
            return Status.UNKNOWN;
        }
        if (node.isArray()) {
            return node.isEmpty() ? Status.CLOSED : Status.OPEN;
        }
        return Status.UNKNOWN; // 非数组（理论上已被校验拦截）
    }

    /**
     * 读取某天的开放时段列表（3.7 日内编排 prompt 素材、3.9 时间线组装共用）。
     *
     * @param openHoursJson POI 的 open_hours JSON（null/空白 = 未知）
     * @param day           星期几
     * @return 三态与 {@link #statusOf} 对齐：{@code null} = 未知（整列 null/空白、某天 null、
     *         结构非法）；空列表 = 确定闭馆；否则为 {@code "HH:mm-HH:mm"} 时段列表
     */
    public static List<String> windowsOf(String openHoursJson, DayOfWeek day) {
        if (openHoursJson == null || openHoursJson.isBlank()) {
            return null;
        }
        final JsonNode root;
        try {
            root = MAPPER.readTree(openHoursJson);
        } catch (Exception e) {
            return null; // 结构非法按未知处理（校验侧已拦截入库，此处防御）
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode node = root.get(keyOf(day));
        if (node == null || node.isNull() || !node.isArray()) {
            return null;
        }
        List<String> windows = new ArrayList<>();
        for (JsonNode span : node) {
            JsonNode open = span.get("open");
            JsonNode close = span.get("close");
            if (open == null || close == null) {
                return null; // 结构非法按未知处理
            }
            windows.add(open.asText() + "-" + close.asText());
        }
        return windows;
    }

    /**
     * 该 POI 是否在整段行程窗口内「每天都是确定闭馆」（3.5.3 闭馆日预检用）。
     *
     * <p>只有「确定闭馆」才阻断：未知（UNKNOWN）不构成冲突——三态语义下无法证明
     * 闭馆即放行（设计说明书 §8.1，NULL 一律放行口径）。</p>
     */
    public static boolean closedEveryDay(String openHoursJson, LocalDate startInclusive, LocalDate endInclusive) {
        if (openHoursJson == null || openHoursJson.isBlank()
                || startInclusive == null || endInclusive == null
                || endInclusive.isBefore(startInclusive)) {
            return false;
        }
        for (LocalDate d = startInclusive; !d.isAfter(endInclusive); d = d.plusDays(1)) {
            if (statusOf(openHoursJson, d.getDayOfWeek()) != Status.CLOSED) {
                return false;
            }
        }
        return true;
    }
}
