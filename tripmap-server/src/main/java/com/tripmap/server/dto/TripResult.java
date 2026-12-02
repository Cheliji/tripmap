package com.tripmap.server.dto;

import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.EvalResult;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 行程规划最终结果（chat 接口终态返回，END 时读 timeline+guide+eval+background 组装）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TripResult {

    @Schema(description = "已确认的出行背景")
    private BackgroundSchema background;

    @Schema(description = "逐日时间线成品（攻略/评测/结果页共同消费）")
    private ItineraryTimeline timeline;

    @Schema(description = "攻略全文（三节 Markdown + 引用来源）")
    private GuideContent guide;

    @Schema(description = "评测结果（五项硬校验 + 软评分 + 问题清单）")
    private EvalResult eval;
}
