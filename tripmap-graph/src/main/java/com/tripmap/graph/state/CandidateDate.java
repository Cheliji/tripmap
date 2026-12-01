package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/**
 * 日内编排的候选日期推荐（任务 3.7.1，设计说明书 §6.3）。
 *
 * <p>date 限行程窗口内；score 为 1~5 推荐分，reason 为 LLM 输出的推荐理由，
 * 供下游日期编排 Agent 参考，不由代码强制执行。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CandidateDate {

    /** 推荐日期（限行程窗口内） */
    private LocalDate date;

    /** 推荐分（1~5） */
    private Integer score;

    /** 推荐理由（LLM 输出，供日期编排 Agent 参考） */
    private String reason;
}
