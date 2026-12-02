package com.tripmap.server.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 对话补全/修正请求（chat 接口，中断恢复用）。
 *
 * @param sessionId  会话 ID（首轮 start 返回）
 * @param userAnswer 本轮回答（补充背景缺失项 / 修正冲突）
 */
public record ChatAnswerRequest(
        @Schema(description = "会话 ID（首轮 start 返回的 sessionId）", example = "a1b2c3d4-...")
        String sessionId,
        @Schema(description = "本轮回答（补充背景缺失项 / 修正冲突）", example = "12月20日到22日")
        String userAnswer
) {
}
