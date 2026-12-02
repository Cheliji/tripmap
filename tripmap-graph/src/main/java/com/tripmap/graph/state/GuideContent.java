package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.List;

/**
 * 攻略内容载体（任务 3.10 定稿，设计说明书 §5 攻略生成节点）。
 *
 * <p>State key：{@link StateKeys#GUIDE}。攻略按已定顺序叙述、禁增删调换景点；
 * 城市概览/注意事项全部来自联网搜索并强制引用来源；是评测「攻略可读性」
 * 的手递手，非持久化副本（评测通过后投影到 session_message.result + SSE 流式）。</p>
 *
 * <p><b>结构化拆分（3.10.1/3.10.2，M4 结果页消费）</b>：城市概览 / 逐日叙述 /
 * 注意事项三块由代码按 LLM 输出分节确定性切分，{@code text} 由代码重新拼装成
 * 完整 Markdown（不直接复用模型原文），保证前端分区渲染与全文展示同源一致。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GuideContent {

    /** 城市概览（风光/历史/美食，事实句均带 [n] 引用；素材不足时为降级引导语） */
    private String cityOverview;

    /** 逐日叙述（按日期升序，顺序与时间线一致） */
    private List<DayGuide> days;

    /** 注意事项（事实句均带 [n] 引用；敏感事项附「出行前二次核实」提示） */
    private String notices;

    /** 攻略全文（由代码按 概览 → 行程安排 → 注意事项 重新拼装的 Markdown） */
    private String text;

    /** 引用来源（序号与正文 [n] 一一对应） */
    private List<GuideSource> sources;

    /** 无来源事实句删除记录（TASKS 2.7.2 后处理产物，供评测/人工 review 核对） */
    private List<String> removedSentences;

    /** 事实素材降级标记：联网搜索无可用来源时为 true（概览/注意事项已降级为引导语，未编造） */
    private boolean factsDegraded;

    /** 单日叙述 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DayGuide {

        /** 出行第 N 天（与 {@link ItineraryTimeline.DayTimeline#getDaySeq()} 对齐） */
        private Integer daySeq;

        /** 日期 */
        private LocalDate date;

        /** 小节标题（如「第 1 天（2026-12-05 周六）」） */
        private String title;

        /** 当日叙述正文（景点出现顺序 = 时间线顺序） */
        private String text;
    }

    /** 引用来源（序号即正文 [n] 的 n） */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GuideSource {

        /** 来源序号（从 1 开始） */
        private int index;

        /** 来源标题 */
        private String title;

        /** 来源 URL（溯源凭据，强制非空——无 URL 结果已在工具层丢弃） */
        private String url;
    }
}
