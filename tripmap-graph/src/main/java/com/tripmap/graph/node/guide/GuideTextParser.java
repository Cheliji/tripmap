package com.tripmap.graph.node.guide;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 攻略 Markdown 分节解析器（任务 3.10.1/3.10.2，纯函数、零 LLM）。
 *
 * <p>依赖 prompt 约定的输出格式：三个二级标题「城市概览 / 行程安排 / 注意事项」，
 * 行程安排下逐日「### 第 N 天（日期 星期）」小节。解析只做确定性切分，
 * <b>不修补内容</b>——缺节/缺天/重复天由 {@link GuideOrderValidator} 报问题并触发重生成。</p>
 *
 * <p>标题匹配刻意放宽（一~四级标题、少量同义标题），减少模型层级笔误导致的无谓重生成；
 * 但"节是否存在"仍严格校验。</p>
 */
public final class GuideTextParser {

    /** 三个二级节（含同义标题，均视为命中） */
    private static final Pattern OVERVIEW_HEADER = Pattern.compile("^#{1,4}\\s*(城市概览|城市介绍)\\s*$");
    private static final Pattern ITINERARY_HEADER = Pattern.compile("^#{1,4}\\s*(行程安排|行程总览|每日行程|行程)\\s*$");
    private static final Pattern NOTICES_HEADER = Pattern.compile("^#{1,4}\\s*(注意事项|出行提醒|旅行注意事项)\\s*$");

    /** 逐日小节标题："### 第 1 天（2026-12-05 周六）"，天数字允许两侧空格 */
    private static final Pattern DAY_HEADER = Pattern.compile("^#{1,4}\\s*第\\s*(\\d+)\\s*天.*$");

    /** 标题行前缀（去掉 # 与空白得到纯标题） */
    private static final Pattern HEADING_PREFIX = Pattern.compile("^#{1,4}\\s*");

    private GuideTextParser() {
    }

    /**
     * 解析攻略全文。
     *
     * @param raw LLM 输出原文（允许 null/空）
     * @return 分节结果（缺失的节正文为 null + 对应 present=false）
     */
    public static Parsed parse(String raw) {
        String text = raw == null ? "" : raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder overview = new StringBuilder();
        StringBuilder itinerary = new StringBuilder();
        StringBuilder notices = new StringBuilder();
        List<DaySection> days = new ArrayList<>();
        DayBuffer dayBuffer = new DayBuffer();

        Section current = Section.NONE;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (OVERVIEW_HEADER.matcher(trimmed).matches()) {
                dayBuffer.flushInto(days);
                current = Section.OVERVIEW;
                continue;
            }
            if (ITINERARY_HEADER.matcher(trimmed).matches()) {
                dayBuffer.flushInto(days);
                current = Section.ITINERARY;
                continue;
            }
            if (NOTICES_HEADER.matcher(trimmed).matches()) {
                dayBuffer.flushInto(days);
                current = Section.NOTICES;
                continue;
            }
            Matcher dayMatcher = DAY_HEADER.matcher(trimmed);
            if (current == Section.ITINERARY && dayMatcher.matches()) {
                dayBuffer.flushInto(days);
                dayBuffer.start(Integer.parseInt(dayMatcher.group(1)),
                        HEADING_PREFIX.matcher(trimmed).replaceFirst("").trim());
                continue;
            }
            switch (current) {
                case OVERVIEW -> overview.append(line).append('\n');
                case NOTICES -> notices.append(line).append('\n');
                case ITINERARY -> {
                    if (dayBuffer.isOpen()) {
                        dayBuffer.append(line);
                    } else {
                        itinerary.append(line).append('\n');
                    }
                }
                case NONE -> {
                    // 三个二级标题之前的内容（模型开场白）丢弃：不属于任何展示分区
                }
            }
        }
        dayBuffer.flushInto(days);

        return new Parsed(trimToNull(overview), List.copyOf(days), trimToNull(notices),
                trimToNull(itinerary),
                containsHeader(text, OVERVIEW_HEADER), containsHeader(text, ITINERARY_HEADER),
                containsHeader(text, NOTICES_HEADER));
    }

    private static boolean containsHeader(String text, Pattern pattern) {
        for (String line : text.split("\n", -1)) {
            if (pattern.matcher(line.trim()).matches()) {
                return true;
            }
        }
        return false;
    }

    private static String trimToNull(StringBuilder sb) {
        String s = sb.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private enum Section {
        NONE, OVERVIEW, ITINERARY, NOTICES
    }

    /** 逐日小节（text 为正文，不含标题行；空段落为 null） */
    public record DaySection(int daySeq, String title, String text) {
    }

    /**
     * 解析结果。
     *
     * @param overview          城市概览正文（缺失为 null）
     * @param days              逐日小节（按出现顺序；重复天号原样保留，由校验报「重复小节」）
     * @param notices           注意事项正文（缺失为 null）
     * @param itineraryPreamble 行程安排节中不属于任何「第 N 天」小节的正文（可为 null）
     * @param overviewPresent   是否存在「城市概览」标题
     * @param itineraryPresent  是否存在「行程安排」标题
     * @param noticesPresent    是否存在「注意事项」标题
     */
    public record Parsed(String overview, List<DaySection> days, String notices, String itineraryPreamble,
                         boolean overviewPresent, boolean itineraryPresent, boolean noticesPresent) {
    }

    /** 单日小节缓冲（可变，解析期间的临时容器） */
    private static final class DayBuffer {

        private Integer daySeq;
        private String title;
        private final StringBuilder body = new StringBuilder();

        boolean isOpen() {
            return daySeq != null;
        }

        void start(int daySeq, String title) {
            this.daySeq = daySeq;
            this.title = title;
            this.body.setLength(0);
        }

        void append(String line) {
            body.append(line).append('\n');
        }

        void flushInto(List<DaySection> target) {
            if (daySeq == null) {
                return;
            }
            String text = body.toString().trim();
            target.add(new DaySection(daySeq, title, text.isEmpty() ? null : text));
            daySeq = null;
            title = null;
            body.setLength(0);
        }
    }
}
