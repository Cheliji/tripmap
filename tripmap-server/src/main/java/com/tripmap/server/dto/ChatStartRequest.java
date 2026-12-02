package com.tripmap.server.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 对话首轮请求（chat 接口，M3 全链路联调用）。
 *
 * @param userInput 首轮自由文本（出行背景描述）
 */
public record ChatStartRequest(
        @Schema(description = "首轮自由文本（出行背景描述，如「杭州三日游，两个人，预算3000」）",
                example = "杭州三日游，两个人，预算3000")
        String userInput
) {
}
