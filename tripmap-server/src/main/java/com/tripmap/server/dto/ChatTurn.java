package com.tripmap.server.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 对话一轮的结果（chat 接口统一返回体 data）。
 *
 * <p>三种终态：</p>
 * <ul>
 *   <li>{@code finished=false}：规划未完成，{@code reply} 为追问/冲突文案，等待用户回答；</li>
 *   <li>{@code finished=true, result != null}：规划成功，{@code result} 为最终行程；</li>
 *   <li>{@code finished=true, result == null}：意图拒绝/系统自述，{@code reply} 为分流文案。</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatTurn {

    @Schema(description = "会话 ID（后续 answer 轮次带上）")
    private String sessionId;

    @Schema(description = "本轮是否已终止（true=已给出最终结果或拒绝文案；false=等待用户补全）")
    private boolean finished;

    @Schema(description = "回复文案：finished=false 时为追问/冲突文案；拒绝时为本轮回复；成功时为空串")
    private String reply;

    @Schema(description = "最终行程结果（finished=true 且规划成功时非空）")
    private TripResult result;
}
