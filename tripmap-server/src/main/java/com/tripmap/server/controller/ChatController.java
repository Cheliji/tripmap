package com.tripmap.server.controller;

import com.tripmap.common.result.Result;
import com.tripmap.server.dto.ChatAnswerRequest;
import com.tripmap.server.dto.ChatStartRequest;
import com.tripmap.server.dto.ChatTurn;
import com.tripmap.server.service.ChatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对话规划接口（M3 全链路联调，chat 接口）。
 *
 * <p>两段式交互：{@code POST /api/chat/start} 发起首轮（自由文本）→ 若返回
 * {@code finished=false} 则按 {@code reply} 追问 → {@code POST /api/chat/answer}
 * 带 {@code sessionId + userAnswer} 补全/修正 → 直至 {@code finished=true}。</p>
 *
 * <p>返回格式遵循统一返回体约定（code=0 成功、data=ChatTurn），SSE 流式攻略输出
 * 留待 M4 4.2 接入（当前攻略全文随终态 result.guide.text 返回）。</p>
 */
@Tag(name = "对话规划", description = "自然语言行程规划对话接口（全链路编排）")
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @Operation(summary = "发起规划", description = "首轮自由文本描述出行背景，返回追问或最终行程")
    @PostMapping("/start")
    public Result<ChatTurn> start(@RequestBody ChatStartRequest request) {
        return Result.ok(chatService.start(request.userInput()));
    }

    @Operation(summary = "补全/修正", description = "按 sessionId 回答背景缺失项或修正冲突，恢复图执行")
    @PostMapping("/answer")
    public Result<ChatTurn> answer(@RequestBody ChatAnswerRequest request) {
        return Result.ok(chatService.answer(request.sessionId(), request.userAnswer()));
    }
}
