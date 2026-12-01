package com.tripmap.graph.node.arrange;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 日内编排 LLM 输出载体（任务 3.7.1，设计说明书 §6.3 两阶段编排链第一阶段）。
 *
 * <p>date 用 String 承接（Jackson 默认 ObjectMapper 无 JSR310 模块），由节点代码
 * 解析为 {@code LocalDate} 并校验限行程窗口内；score 的 1~5 区间由 JSON Schema 约束。
 * 本类只是 LLM 输出形状，节点校验通过后转换为 State 载体
 * {@code com.tripmap.graph.state.DayArrangeResult}。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ArrangeProposal {

    /** 簇内游览顺序（poiId 有序列表；节点校验：恰为簇内全集，不增不减不重复） */
    private List<Long> orderedPoiIds;

    /** 行程窗口内逐日推荐评分（节点校验：窗口内每天恰好一条、日期限窗口内） */
    private List<DateScore> candidateDates;

    /** 单个日期的推荐评分 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DateScore {

        /** 推荐日期（yyyy-MM-dd，限行程窗口内，代码校验） */
        private String date;

        /** 推荐分（1~5，Schema 约束） */
        private Integer score;

        /** 推荐理由（供下游日期编排 Agent 参考） */
        private String reason;
    }
}
