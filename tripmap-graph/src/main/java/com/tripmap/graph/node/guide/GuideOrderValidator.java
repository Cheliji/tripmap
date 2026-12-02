package com.tripmap.graph.node.guide;

import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.util.Weekdays;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 攻略输出后校验（任务 3.10.3，纯函数、零 Token）：景点顺序与计划一致，不一致则重生成（≤2 次）。
 *
 * <p><b>校验口径</b>（设计说明书 §5「攻略只叙述不改序」）：</p>
 * <ol>
 *   <li>三个二级节（城市概览 / 行程安排 / 注意事项）必须存在；</li>
 *   <li>行程安排下的「第 N 天」小节必须与时间线逐日一一对应（不缺、不重、不增）；</li>
 *   <li>每天叙述中时间线的景点必须全部出现，且<b>首次出现顺序</b>与计划顺序一致
 *       （缺名 = 删景点，逆序 = 调换景点，均不合格）；</li>
 *   <li>某天叙述里出现计划外景点无法穷举识别（自由文本），由 prompt 红线约束 + 评测
 *       「攻略可读性」软评分兜底；本校验负责可确定性判定的部分。</li>
 * </ol>
 *
 * <p>这是 LLM 之后的确定性裁决：模型自己说"改不了顺序"不算数，代码按名字定位核对。</p>
 */
public final class GuideOrderValidator {

    private GuideOrderValidator() {
    }

    /**
     * 校验解析结果与时间线是否一致。
     *
     * @param parsed   攻略分节解析结果
     * @param timeline 已定时间线（顺序唯一事实来源）
     * @return 问题清单（空 = 通过）；每条都是可读中文，直接作为重生成反馈
     */
    public static List<String> validate(GuideTextParser.Parsed parsed, ItineraryTimeline timeline) {
        List<String> problems = new ArrayList<>();
        if (!parsed.overviewPresent()) {
            problems.add("缺少「## 城市概览」小节（三个二级标题必须齐全）");
        }
        if (!parsed.itineraryPresent()) {
            problems.add("缺少「## 行程安排」小节（三个二级标题必须齐全）");
        }
        if (!parsed.noticesPresent()) {
            problems.add("缺少「## 注意事项」小节（三个二级标题必须齐全）");
        }

        // 天号 → 小节（重复天号单独报问题）
        Map<Integer, GuideTextParser.DaySection> sectionByDay = new LinkedHashMap<>();
        for (GuideTextParser.DaySection section : parsed.days()) {
            if (sectionByDay.putIfAbsent(section.daySeq(), section) != null) {
                problems.add("「第 " + section.daySeq() + " 天」小节重复出现（每天恰好一个小节）");
            }
        }

        List<ItineraryTimeline.DayTimeline> days = timeline == null || timeline.getDays() == null
                ? List.of() : timeline.getDays();
        for (ItineraryTimeline.DayTimeline day : days) {
            Integer daySeq = day.getDaySeq();
            GuideTextParser.DaySection section = sectionByDay.remove(daySeq);
            if (section == null) {
                problems.add("缺少「### 第 " + daySeq + " 天（" + day.getDate() + "）小节」");
                continue;
            }
            checkStopOrder(daySeq, section.text(), day, problems);
        }
        for (Integer extraDay : sectionByDay.keySet()) {
            problems.add("「第 " + extraDay + " 天」不在行程内（不得增加天数或挪动景点到新的一天）");
        }
        return problems;
    }

    /** 单日顺序核对：按计划顺序逐个在正文中顺序定位景点名（首次出现位置必须递增） */
    private static void checkStopOrder(int daySeq, String text, ItineraryTimeline.DayTimeline day,
                                       List<String> problems) {
        String body = text == null ? "" : text;
        List<ItineraryTimeline.Stop> stops = day.getStops() == null ? List.of() : day.getStops();
        String planOrder = stops.stream().map(ItineraryTimeline.Stop::getPoiName).reduce((a, b) -> a + " → " + b)
                .orElse("（无景点）");
        int cursor = 0;
        for (ItineraryTimeline.Stop stop : stops) {
            String name = stop.getPoiName();
            if (name == null || name.isBlank()) {
                continue;
            }
            int index = body.indexOf(name, cursor);
            if (index >= 0) {
                cursor = index + name.length();
                continue;
            }
            int anywhere = body.indexOf(name);
            if (anywhere < 0) {
                problems.add("第 " + daySeq + " 天（" + day.getDate() + " " + Weekdays.label(day.getDate())
                        + "）未提及「" + name + "」——景点不得删减");
            } else {
                problems.add("第 " + daySeq + " 天「" + name + "」的出现顺序与计划不一致"
                        + "（计划顺序：" + planOrder + "）——景点只叙述、不得调换顺序");
            }
        }
    }
}
