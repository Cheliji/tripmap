package com.tripmap.server.service;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripmap.common.exception.BizException;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.edge.NodeIds;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.EvalResult;
import com.tripmap.graph.state.GuideContent;
import com.tripmap.graph.state.ItineraryTimeline;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.server.dto.ChatTurn;
import com.tripmap.server.dto.TripResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/**
 * 对话编排服务（M3 全链路联调）：封装「首轮跑图 / 中断追问 / 恢复续跑 / 终态组装」。
 *
 * <p>会话以 {@code threadId = sessionId} 绑定到 {@link CompiledGraph} 的 MemorySaver
 * checkpoint；首轮 {@code call} 停在中断点（await_answer）或跑到 END。中断恢复用
 * {@code resume(HumanFeedback)} 注入 {@code user_answer}（1.0.0.4 实测口径，见参考文档 §8.1）。</p>
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final CompiledGraph graph;
    private final ObjectMapper objectMapper;

    public ChatService(CompiledGraph graph, ObjectMapper objectMapper) {
        this.graph = graph;
        this.objectMapper = objectMapper;
    }

    /** 首轮：生成新会话并跑图（停在中断点或 END） */
    public ChatTurn start(String userInput) {
        String sessionId = UUID.randomUUID().toString();
        log.info("对话开始：sessionId={}，userInput={}", sessionId, abbreviate(userInput));
        return run(sessionId, () -> graph.call(
                Map.of(StateKeys.USER_INPUT, userInput == null ? "" : userInput), config(sessionId)));
    }

    /** 补全/修正轮：注入 user_answer 后从断点恢复 */
    public ChatTurn answer(String sessionId, String userAnswer) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new BizException(ResultCode.PARAM_MISSING, "缺少必填参数: sessionId");
        }
        log.info("对话恢复：sessionId={}，userAnswer={}", sessionId, abbreviate(userAnswer));
        return run(sessionId, () -> graph.resume(
                new OverAllState.HumanFeedback(
                        Map.of(StateKeys.USER_ANSWER, userAnswer == null ? "" : userAnswer), null),
                config(sessionId)));
    }

    /** 跑图并读本轮结果（返回值为 in-memory 类型化 State，避免 checkpoint JSON 反序列化成 Map） */
    private ChatTurn run(String sessionId, java.util.function.Supplier<java.util.Optional<OverAllState>> executor) {
        OverAllState state = executor.get().orElseThrow(
                () -> new IllegalStateException("图执行无返回状态（属图装配错误）"));
        String next = graph.getState(config(sessionId)).next();
        log.info("本轮图执行结束：sessionId={}，next_node={}", sessionId, next);

        if (NodeIds.AWAIT_ANSWER.equals(next)) {
            String reply = readReply(state);
            log.info("本轮停在对话等待中断点，追问文案：{}", abbreviate(reply));
            return ChatTurn.builder().sessionId(sessionId).finished(false).reply(reply).build();
        }

        // 终态（END）：规划成功（有 timeline）或拒绝/自述（无 timeline，靠 reply 透出）
        TripResult result = assemble(state);
        if (result.getTimeline() != null) {
            log.info("规划完成：{} 天，硬校验{}，软评分{}", dayCount(result),
                    result.getEval() != null && result.getEval().isHardChecksPassed() ? "通过" : "未通过",
                    result.getEval() != null && result.getEval().getSoftScore() != null
                            ? result.getEval().getSoftScore().toPlainString() : "未评分");
            return ChatTurn.builder().sessionId(sessionId).finished(true).reply("").result(result).build();
        }
        String reply = readReply(state);
        log.info("本轮为拒绝/自述分流，回复文案：{}", abbreviate(reply));
        return ChatTurn.builder().sessionId(sessionId).finished(true).reply(reply).result(null).build();
    }

    /** 追问/分流文案：意图回复 > 背景追问 > 可行性回复（三个 key 只有一个非空） */
    private String readReply(OverAllState state) {
        String reply = state.value(StateKeys.INTENT_REPLY, String.class).orElse("");
        if (!reply.isEmpty()) {
            return reply;
        }
        reply = state.value(StateKeys.BACKGROUND_REPLY, String.class).orElse("");
        if (!reply.isEmpty()) {
            return reply;
        }
        return state.value(StateKeys.FILTER_REPLY, String.class).orElse("");
    }

    /** 终态组装：读 timeline+guide+eval+background（Map 形态经 ObjectMapper 兜底转类型） */
    private TripResult assemble(OverAllState state) {
        return TripResult.builder()
                .background(read(state, StateKeys.BACKGROUND, BackgroundSchema.class))
                .timeline(read(state, StateKeys.TIMELINE, ItineraryTimeline.class))
                .guide(read(state, StateKeys.GUIDE, GuideContent.class))
                .eval(read(state, StateKeys.EVAL, EvalResult.class))
                .build();
    }

    private <T> T read(OverAllState state, String key, Class<T> type) {
        T typed = state.value(key, type).orElse(null);
        if (typed != null) {
            return typed;
        }
        Object raw = state.value(key).orElse(null);
        if (raw == null) {
            return null;
        }
        log.warn("State key {} 非 {} 形态（{}），经 ObjectMapper 转换兜底", key, type.getSimpleName(),
                raw.getClass().getName());
        return objectMapper.convertValue(raw, type);
    }

    private static RunnableConfig config(String threadId) {
        return RunnableConfig.builder().threadId(threadId).build();
    }

    private static int dayCount(TripResult result) {
        return result.getTimeline() != null && result.getTimeline().getDays() != null
                ? result.getTimeline().getDays().size() : 0;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "<null>";
        }
        return text.length() <= 80 ? text : text.substring(0, 80) + "…";
    }
}
