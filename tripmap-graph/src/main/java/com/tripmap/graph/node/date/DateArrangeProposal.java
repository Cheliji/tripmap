package com.tripmap.graph.node.date;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 日期编排 LLM 输出载体（任务 3.8.1，设计说明书 §6.3 两阶段编排链第二阶段）。
 *
 * <p>date 用 String 承接（Jackson 默认 ObjectMapper 无 JSR310 模块，同
 * {@code ArrangeProposal} 口径），由节点代码解析为 {@code LocalDate} 并校验
 * 限行程窗口内。本类只是 LLM 输出形状，节点校验通过后转换为 State 载体
 * {@code com.tripmap.graph.state.DateMapping}。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class DateArrangeProposal {

    /** 簇↔日期分配（节点校验：双射——每个簇恰好一次、每个日期恰好一个簇、日期限窗口内） */
    private List<Assignment> assignments;

    /** 单条簇→日期分配 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Assignment {

        /** 簇编号（clusterSeq，白名单回库校验：清单外编号直接拒绝重问） */
        private Integer clusterSeq;

        /** 分配的行程日期（yyyy-MM-dd，限行程窗口内，代码校验） */
        private String date;
    }
}
