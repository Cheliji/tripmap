package com.tripmap.graph.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 单项硬校验结果（任务 3.11.1，设计说明书 §7.1）。
 *
 * <p>{@link #detail} 是该项的确定性计算摘要（如"门票 120 + 餐饮 400 + 市内交通 60 = 580 元 / 预算 5000 元"），
 * 直接进日志供人工复核，断言之外还能看懂程序到底算出了什么。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HardCheckResult {

    /** 校验项 */
    private HardCheckType type;

    /** 是否通过 */
    private boolean passed;

    /** 计算摘要（人读，日志/结果页展示） */
    private String detail;

    /** 违例明细（空 = 通过） */
    private List<String> violations;
}
