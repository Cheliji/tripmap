package com.tripmap.graph.node.guide;

import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * 攻略生成节点口径配置（任务 3.10，设计说明书 §5/§14）。
 *
 * <p>可调口径集中在此，节点代码不写裸常量：联网搜索的查询模板与来源上限、
 * 顺序校验不合格的重生成次数、天气预报窗口、敏感事项关键词与二次核实提示文案。</p>
 *
 * <p>纯代码依赖注入（graph 层零 Spring），装配层按需覆写；MVP 用
 * {@link #mvpDefault()} 口径。</p>
 */
@Getter
@Builder
public class GuideConfig {

    /** 联网搜索查询模板（{city} 占位；由代码从背景装配，不经模型生成） */
    @Builder.Default
    private final List<String> searchQueries = List.of(
            "{city} 旅游 城市概况 历史文化 风光",
            "{city} 特色美食 小吃 推荐",
            "{city} 旅游 注意事项 预约 禁忌 交通");

    /** 最多保留的来源条数（引用序号 [n] 的上界，控制 prompt 体积） */
    @Builder.Default
    private final int maxSources = 12;

    /** 来源摘要截断长度（字符） */
    @Builder.Default
    private final int maxSummaryLength = 120;

    /** 顺序校验不合格时的重生成次数上限（TASKS 3.10.3：≤2 次，即最多 3 次调用） */
    @Builder.Default
    private final int maxRegenerate = 2;

    /** 天气预报窗口（天，与天气工具 1~15 天上限一致；超窗日期按远期降级文案处理） */
    @Builder.Default
    private final int forecastDays = 15;

    /** 敏感事项关键词：命中即要求注意事项附「出行前二次核实」提示（TASKS 3.10.2） */
    @Builder.Default
    private final List<String> sensitiveKeywords = List.of(
            "预约", "禁忌", "禁止", "限流", "关闭", "门票", "安全", "实名");

    /** 已含核实引导的标记词（避免重复追加） */
    @Builder.Default
    private final String verifyKeyword = "核实";

    /** 敏感事项二次核实提示（无事实断言，故无需引用来源） */
    @Builder.Default
    private final String verifyHint = "以上涉及预约、禁忌等敏感事项，请在出行前通过官方渠道再次核实。";

    /** 联网素材为空时的城市概览降级文案（不编造，只引导） */
    @Builder.Default
    private final String overviewFallback = "本次未获取到可引用的联网素材，城市概览暂缺，建议出行前查阅官方旅游介绍。";

    /** 联网素材为空时的注意事项降级文案（不编造，只引导） */
    @Builder.Default
    private final String noticesFallback = "本次未获取到可引用的联网素材，注意事项暂缺，建议出行前查阅官方渠道。";

    /** 远期天气降级提示（行程窗口超出预报窗口或天气服务不可用时追加到注意事项） */
    @Builder.Default
    private final String farWeatherHint = "行程中部分日期暂无天气预报（超出预报窗口或天气服务不可用），本攻略天气信息仅作参考，请出行前一周再次确认。";

    /** MVP 默认口径 */
    public static GuideConfig mvpDefault() {
        return GuideConfig.builder().build();
    }
}
