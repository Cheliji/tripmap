package com.tripmap.graph.edge;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;

import java.util.Map;

/**
 * 对话等待节点（任务 3.4.3/3.4.4 落地点，设计说明书 §5 中断/恢复）。
 *
 * <p>纯占位中断点：图装配以 {@code interruptBefore} 声明本节点，使「背景未完备 / 候选筛选
 * 冲突 / 聚类不可行」三种回到对话环节的场景在进入本节点前暂停，等待用户回答。恢复执行
 * （{@code CompiledGraph#resume(OverAllState.HumanFeedback, RunnableConfig)}）时，本节点把
 * 调用方注入的 {@code user_answer}（经 {@link OverAllState.HumanFeedback} 携带）作为状态增量
 * 回写，随后经固定边回到 {@link NodeIds#COLLECT_BACKGROUND}，由背景收集节点消费
 * {@code user_answer} 并决定继续追问还是放行下游。</p>
 *
 * <p>本节点自身不产生业务输出；回复文案由上游节点写进 {@code background_reply} /
 * {@code filter_reply}，中断期间由调用方读 State 透出给用户。</p>
 */
public final class AwaitAnswerNode implements NodeAction {

    public static final AwaitAnswerNode INSTANCE = new AwaitAnswerNode();

    private AwaitAnswerNode() {
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        // 恢复后把 HumanFeedback 携带的用户回答回写 State（无反馈时为空增量）
        OverAllState.HumanFeedback feedback = state.humanFeedback();
        return feedback == null ? Map.of() : feedback.data();
    }
}
