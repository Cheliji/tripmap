package com.tripmap.graph.node.guide;

import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.util.Weekdays;
import com.tripmap.tool.search.WebSearchTool;
import com.tripmap.tool.search.dto.SearchSourceItem;
import com.tripmap.tool.search.dto.WebSearchInput;
import com.tripmap.tool.search.dto.WebSearchOutput;
import com.tripmap.tool.weather.WeatherQueryTool;
import com.tripmap.tool.weather.dto.DailyWeather;
import com.tripmap.tool.weather.dto.WeatherQueryInput;
import com.tripmap.tool.weather.dto.WeatherQueryOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 攻略事实素材采集器（任务 3.10.1/3.10.2，事实全部来自工具，AGENTS.md 原则 2）。
 *
 * <p>两类素材，均确定性采集、不经模型生成：</p>
 * <ol>
 *   <li><b>联网搜索</b>（{@link WebSearchTool}，强制带来源）：按 {@link GuideConfig} 的查询模板
 *       依次搜「城市概况/历史风光」「特色美食」「注意事项」，结果统一重编引用序号 {@code [n]}
 *       （从 1 开始、跨查询连续）；无 URL 条目已在工具层丢弃；全部查询为空 → {@code degraded=true}，
 *       攻略概览/注意事项降级为引导语，模型不得凭空补内容（设计说明书 §2.2/§14）；</li>
 *   <li><b>逐日天气</b>（{@link WeatherQueryTool}）：一次查询覆盖行程窗口，超预报窗口的尾部日期
 *       显式标注「无预报（历史气候参考）」，模型不得编造天气（§6.4 / §14 远期天气降级）。</li>
 * </ol>
 *
 * <p>纯 Java 组件（构造注入两个工具），单测可直接打桩。</p>
 */
public class GuideMaterialCollector {

    private static final Logger log = LoggerFactory.getLogger(GuideMaterialCollector.class);

    private final WebSearchTool webSearchTool;
    private final WeatherQueryTool weatherQueryTool;
    private final GuideConfig config;

    public GuideMaterialCollector(WebSearchTool webSearchTool, WeatherQueryTool weatherQueryTool,
                                  GuideConfig config) {
        this.webSearchTool = webSearchTool;
        this.weatherQueryTool = weatherQueryTool;
        this.config = config;
    }

    /**
     * 采集攻略素材。
     *
     * @param background 背景（城市/日期）
     * @param timeline   已定时间线（逐日日期）
     */
    public Material collect(BackgroundSchema background, ItineraryTimeline timeline) {
        List<GuideContent.GuideSource> sources = new ArrayList<>();
        StringBuilder searchBlock = new StringBuilder();
        for (String template : config.getSearchQueries()) {
            if (sources.size() >= config.getMaxSources()) {
                break;
            }
            String query = template.replace("{city}", background.getCity());
            final WebSearchOutput output;
            try {
                output = webSearchTool.execute(WebSearchInput.builder().query(query).build());
            } catch (RuntimeException e) {
                // 联网素材靠“有则引用、无则降级”，单次搜索失败不得拖垮整份行程（非阻塞选型，§14）
                log.warn("攻略素材：查询「{}」失败，按无来源降级：{}", query, e.getMessage());
                continue;
            }
            List<SearchSourceItem> results = output == null || output.getResults() == null
                    ? List.of() : output.getResults();
            if (results.isEmpty()) {
                log.warn("攻略素材：查询「{}」无可用来源，跳过", query);
                continue;
            }
            for (SearchSourceItem item : results) {
                if (sources.size() >= config.getMaxSources()) {
                    break;
                }
                int index = sources.size() + 1;
                sources.add(GuideContent.GuideSource.builder()
                        .index(index)
                        .title(item.getTitle() == null ? "未命名来源" : item.getTitle())
                        .url(item.getUrl())
                        .build());
                searchBlock.append('[').append(index).append("] 标题：")
                        .append(item.getTitle() == null ? "未命名来源" : item.getTitle()).append('\n')
                        .append("    摘要：").append(summarize(item)).append('\n');
            }
        }
        boolean degraded = sources.isEmpty();
        if (degraded) {
            log.warn("攻略素材：联网搜索全部为空，城市概览/注意事项降级为引导语（禁止编造事实）");
        }

        WeatherBlock weather = buildWeatherBlock(background, timeline);
        log.info("攻略素材就绪：来源 {} 条（上限 {}），天气天数 {}（远期降级 {}），素材降级={}",
                sources.size(), config.getMaxSources(), weather.dayCount(), weather.hasFarDates(), degraded);
        return new Material(sources, searchBlock.toString().trim(), weather.text(), degraded,
                weather.hasFarDates(), weather.notes());
    }

    // ===================== 天气 =====================

    /** 逐日天气素材（超预报窗口日期显式标注无预报，禁止编造） */
    private WeatherBlock buildWeatherBlock(BackgroundSchema background, ItineraryTimeline timeline) {
        List<ItineraryTimeline.DayTimeline> days = timeline == null || timeline.getDays() == null
                ? List.of() : timeline.getDays();
        if (days.isEmpty()) {
            return new WeatherBlock("（无行程日期，无法提供天气）", 0, false, List.of());
        }
        int dayCount = BackgroundRules.dayCount(background);
        int queryDays = Math.min(dayCount, config.getForecastDays());
        final WeatherQueryOutput output;
        try {
            output = weatherQueryTool.execute(WeatherQueryInput.builder()
                    .city(background.getCity())
                    .startDate(background.getStartDate())
                    .days(queryDays)
                    .build());
        } catch (RuntimeException e) {
            // 天气为非阻塞素材：服务不可用时全部按“无预报”降级，不阻断攻略生成
            log.warn("攻略素材：天气查询失败，全部日期按无预报降级：{}", e.getMessage());
            return new WeatherBlock("（天气服务暂不可用：逐日均无预报，禁止编造具体天气，出行前请再次确认）",
                    days.size(), true, List.of("天气工具调用失败：" + e.getMessage()));
        }
        Map<String, DailyWeather> byDate = new HashMap<>();
        if (output != null && output.getDaily() != null) {
            for (DailyWeather weather : output.getDaily()) {
                if (weather.getDate() != null) {
                    byDate.put(weather.getDate(), weather);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        List<String> notes = new ArrayList<>();
        boolean hasFarDates = false;
        int covered = 0;
        for (ItineraryTimeline.DayTimeline day : days) {
            LocalDate date = day.getDate();
            sb.append("第 ").append(day.getDaySeq()).append(" 天 ").append(date)
                    .append("（").append(Weekdays.label(date)).append("）：");
            DailyWeather weather = byDate.get(date.toString());
            if (weather == null || weather.isDegraded()) {
                hasFarDates = true;
                sb.append("无预报（超出预报窗口，本攻略按历史气候参考提醒，禁止编造具体天气）\n");
                continue;
            }
            covered++;
            sb.append(nullToEmpty(weather.getDayCondition())).append(" / 夜间")
                    .append(nullToEmpty(weather.getNightCondition()))
                    .append("，").append(temperature(weather.getTempMinC(), weather.getTempMaxC()))
                    .append("，降水概率 ").append(percent(weather.getPrecipProbabilityPct()))
                    .append('\n');
        }
        if (hasFarDates) {
            notes.add("行程含超出预报窗口的日期：天气按历史气候参考标注，禁止编造");
        }
        if (output != null && output.isDegraded() && !hasFarDates) {
            notes.add("天气工具整体降级（部分日期无真实预报）");
        }
        log.info("攻略素材：天气查询 {} 天，真实覆盖 {} 天，远期降级={}", queryDays, covered, hasFarDates);
        return new WeatherBlock(sb.toString().trim(), days.size(), hasFarDates, notes);
    }

    private static String temperature(Double min, Double max) {
        if (min == null && max == null) {
            return "气温未知";
        }
        return num(min) + "~" + num(max) + "℃";
    }

    private static String percent(Double value) {
        return value == null ? "未知" : num(value) + "%";
    }

    private static String num(Double value) {
        if (value == null) {
            return "?";
        }
        return value == Math.rint(value) ? String.valueOf(value.intValue()) : String.valueOf(value);
    }

    private static String nullToEmpty(String value) {
        return value == null || value.isBlank() ? "未知" : value;
    }

    private String summarize(SearchSourceItem item) {
        String text = item.getSummary();
        if (text == null || text.isBlank()) {
            text = item.getContent();
        }
        if (text == null || text.isBlank()) {
            return "（无摘要，仅可引用标题与链接）";
        }
        String flattened = text.replaceAll("\\s+", " ").trim();
        int max = config.getMaxSummaryLength();
        return flattened.length() <= max ? flattened : flattened.substring(0, max - 1) + "…";
    }

    /** 天气素材（文本 + 远期降级标记 + 提示） */
    private record WeatherBlock(String text, int dayCount, boolean hasFarDates, List<String> notes) {
    }

    /**
     * 攻略素材集合。
     *
     * @param sources        引用来源（序号即正文 [n]）
     * @param searchBlock    注入 prompt 的联网素材文本（[n] 标题 + 摘要）
     * @param weatherBlock   注入 prompt 的逐日天气文本（远期日期标注无预报）
     * @param degraded       联网素材为空（概览/注意事项需降级，禁止编造）
     * @param farWeather     行程含超出预报窗口的日期（注意事项追加远期天气提示）
     * @param notes          采集期提示（日志/评测/人工 review 用）
     */
    public record Material(List<GuideContent.GuideSource> sources, String searchBlock, String weatherBlock,
                           boolean degraded, boolean farWeather, List<String> notes) {
    }
}
