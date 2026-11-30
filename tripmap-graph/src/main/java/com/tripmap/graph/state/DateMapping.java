package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.Map;

/**
 * 簇↔日期双射（任务 3.6.4，设计说明书 §6.3 两阶段编排链第二阶段）。
 *
 * <p>State key：{@link StateKeys#DATE_MAPPING}。日期编排 Agent 只做日期编排：
 * 不改簇内顺序、不跨簇挪景点；代码校验输出为双射（簇不重复、日期不重复、
 * 日期限行程窗口内）。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DateMapping {

    /** clusterSeq -> 行程日期（双射：key 与 value 均不重复） */
    private Map<Integer, LocalDate> clusterToDate;
}
