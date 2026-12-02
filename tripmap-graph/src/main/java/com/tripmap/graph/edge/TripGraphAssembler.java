package com.tripmap.graph.edge;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.serializer.plain_text.PlainTextStateSerializer;
import com.tripmap.graph.eval.EvalRoute;
import com.tripmap.graph.node.background.BackgroundCollectNode;
import com.tripmap.graph.node.candidate.CandidateFilterNode;
import com.tripmap.graph.node.cluster.ClusterNode;
import com.tripmap.graph.node.intent.IntentCheckNode;
import com.tripmap.graph.state.StateKeys;

import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 编排主图装配器（任务 3.12.1，设计说明书 §5 全流程）。
 *
 * <p>把 3.3~3.11 已实现的九个节点按「节点自治路由」接线为一条直通主链 +
 * 拒绝分支（R1）+ 对话中断环 + 评测局部回退环：</p>
 *
 * <pre>
 * START → intent_check ──通过──→ collect_background ──完备──→ filter_candidates ──成功──→ cluster
 *            │ 拒绝 R1                  │ 未完备                      │ 冲突                     │ 不可行
 *            ↓                          ↓                             ↓                         ↓
 *           END                     await_answer ←───────────────────┴─────────────────────────┘
 *                                        │（固定边，恢复后）
 *                                        ↓
 *                                collect_background
 *
 * cluster ──成功──→ day_arrange → date_arrange → timeline → guide → eval
 * eval ──通过/超限──→ END
 * eval ──回退──→ cluster / filter_candidates / timeline / guide（单目标，经 fix_hint 携带修复依据）
 * </pre>
 *
 * <p><b>路由口径</b>：所有条件边统一读 {@link StateKeys#NEXT_NODE}（代码决定，LLM 不决定
 * 图走向）；「回到对话环节」的三种来源（背景未完备 / 候选冲突 / 聚类不可行）都映射到
 * {@link NodeIds#AWAIT_ANSWER} 中断点，由调用方读回复文案、注入 {@code user_answer} 后恢复。</p>
 *
 * <p><b>中断点</b>（任务 3.4.3/3.4.4）：{@code interruptBefore(await_answer)}——背景收集节点的
 * 单轮纯函数契约不变，图级「问 → 用户答 → 再问」由本装配器在
 * {@code collect_background → await_answer(interruptBefore) → collect_background} 回边落地。</p>
 *
 * <p><b>使用</b>（graph 模块零 Spring，节点实例由装配层构造注入）：</p>
 * <pre>
 * CompiledGraph graph = new TripGraphAssembler(intent, background, candidate, cluster,
 *         dayArrange, dateArrange, timeline, guide, eval).assemble();
 * RunnableConfig cfg = RunnableConfig.builder().threadId(sessionId).build();
 * graph.call(Map.of(StateKeys.USER_INPUT, text), cfg);   // 停在 await_answer（中断）
 * // 中断后：读 graph.getState(cfg).state() 取 background_reply/filter_reply 透出给用户
 * // 用户回答后恢复（1.0.0.4：resume + HumanFeedback 注入 user_answer）：
 * graph.resume(new OverAllState.HumanFeedback(Map.of(StateKeys.USER_ANSWER, answer), null), cfg);
 * </pre>
 */
public class TripGraphAssembler {

    /** MemorySaver 注册名（参考文档 §2.5/§8：register 需 type 字符串） */
    public static final String SAVER_TYPE_MEMORY = "memory";

    private final NodeAction intentCheck;
    private final NodeAction collectBackground;
    private final NodeAction filterCandidates;
    private final NodeAction cluster;
    private final NodeAction dayArrange;
    private final NodeAction dateArrange;
    private final NodeAction timeline;
    private final NodeAction guide;
    private final NodeAction eval;
    private final PlainTextStateSerializer stateSerializer;

    public TripGraphAssembler(NodeAction intentCheck,
                              NodeAction collectBackground,
                              NodeAction filterCandidates,
                              NodeAction cluster,
                              NodeAction dayArrange,
                              NodeAction dateArrange,
                              NodeAction timeline,
                              NodeAction guide,
                              NodeAction eval) {
        this(intentCheck, collectBackground, filterCandidates, cluster, dayArrange, dateArrange,
                timeline, guide, eval, null);
    }

    /**
     * @param stateSerializer 自定义 State 序列化器（nullable）：为 null 时用 graph-core 默认
     *                        Jackson 序列化器；state 含 {@code java.time.LocalDate/LocalTime}
     *                        等 JSR310 类型时必须传入注册了 JavaTimeModule 的序列化器（见 §6）
     */
    public TripGraphAssembler(NodeAction intentCheck,
                              NodeAction collectBackground,
                              NodeAction filterCandidates,
                              NodeAction cluster,
                              NodeAction dayArrange,
                              NodeAction dateArrange,
                              NodeAction timeline,
                              NodeAction guide,
                              NodeAction eval,
                              PlainTextStateSerializer stateSerializer) {
        this.intentCheck = intentCheck;
        this.collectBackground = collectBackground;
        this.filterCandidates = filterCandidates;
        this.cluster = cluster;
        this.dayArrange = dayArrange;
        this.dateArrange = dateArrange;
        this.timeline = timeline;
        this.guide = guide;
        this.eval = eval;
        this.stateSerializer = stateSerializer;
    }

    /** 建图（不编译）：供拓扑/路由观测与定制编译使用 */
    public StateGraph buildStateGraph() throws GraphStateException {
        StateGraph graph = (stateSerializer == null
                ? new StateGraph()
                : new StateGraph(() -> new java.util.HashMap<>(), stateSerializer))
                .addNode(NodeIds.INTENT_CHECK, node_async(intentCheck))
                .addNode(NodeIds.COLLECT_BACKGROUND, node_async(collectBackground))
                .addNode(NodeIds.AWAIT_ANSWER, node_async(AwaitAnswerNode.INSTANCE))
                .addNode(NodeIds.FILTER_CANDIDATES, node_async(filterCandidates))
                .addNode(NodeIds.CLUSTER, node_async(cluster))
                .addNode(NodeIds.DAY_ARRANGE, node_async(dayArrange))
                .addNode(NodeIds.DATE_ARRANGE, node_async(dateArrange))
                .addNode(NodeIds.TIMELINE, node_async(timeline))
                .addNode(NodeIds.GUIDE, node_async(guide))
                .addNode(NodeIds.EVAL, node_async(eval));

        // ===== 固定边：确定性直通主链 =====
        graph.addEdge(START, NodeIds.INTENT_CHECK);
        graph.addEdge(NodeIds.AWAIT_ANSWER, NodeIds.COLLECT_BACKGROUND);
        graph.addEdge(NodeIds.DAY_ARRANGE, NodeIds.DATE_ARRANGE);
        graph.addEdge(NodeIds.DATE_ARRANGE, NodeIds.TIMELINE);
        graph.addEdge(NodeIds.TIMELINE, NodeIds.GUIDE);
        graph.addEdge(NodeIds.GUIDE, NodeIds.EVAL);

        // ===== 条件边：读 next_node，映射表即「节点权限边界」 =====
        // 意图校验：通过 → 背景收集；拒绝/自述 → END（拒绝分支 R1）
        graph.addConditionalEdges(NodeIds.INTENT_CHECK, router(),
                Map.of(IntentCheckNode.NEXT_COLLECT_BACKGROUND, NodeIds.COLLECT_BACKGROUND,
                        END, END));

        // 背景收集：完备 → 候选筛选；未完备 → 对话等待（中断点）
        graph.addConditionalEdges(NodeIds.COLLECT_BACKGROUND, router(),
                Map.of(BackgroundCollectNode.NEXT_CANDIDATES, NodeIds.FILTER_CANDIDATES,
                        BackgroundCollectNode.NEXT_SELF, NodeIds.AWAIT_ANSWER));

        // 候选筛选：成功 → 聚类；可行性冲突 → 对话等待（中断点）
        graph.addConditionalEdges(NodeIds.FILTER_CANDIDATES, router(),
                Map.of(CandidateFilterNode.NEXT_CLUSTER, NodeIds.CLUSTER,
                        CandidateFilterNode.NEXT_DIALOGUE, NodeIds.AWAIT_ANSWER));

        // 聚类：成功 → 日内编排；不可行（300002）→ 对话等待（中断点）
        graph.addConditionalEdges(NodeIds.CLUSTER, router(),
                Map.of(ClusterNode.NEXT_DAY_ARRANGE, NodeIds.DAY_ARRANGE,
                        ClusterNode.NEXT_DIALOGUE, NodeIds.AWAIT_ANSWER));

        // 评测：通过/超限 → END；局部回退 → 单目标节点（通勤→聚类 / 开放时间·预算·偏好→候选筛选 / 节奏→时间线 / 攻略可读性→攻略）
        graph.addConditionalEdges(NodeIds.EVAL, router(),
                Map.of(EvalRoute.CLUSTER.getNodeId(), NodeIds.CLUSTER,
                        EvalRoute.CANDIDATE_FILTER.getNodeId(), NodeIds.FILTER_CANDIDATES,
                        EvalRoute.TIMELINE.getNodeId(), NodeIds.TIMELINE,
                        EvalRoute.GUIDE.getNodeId(), NodeIds.GUIDE,
                        END, END));

        return graph;
    }

    /**
     * 装配并编译：MemorySaver + {@code interruptBefore(await_answer)}（MVP 默认接线）。
     * 同一 {@code threadId} 的多次调用共享会话状态（checkpoint），中断后经
     * {@code updateState} 注入回答、{@code fluxStream(null, config)} 恢复。
     */
    public CompiledGraph assemble() throws GraphStateException {
        return assemble(CompileConfig.builder()
                .saverConfig(SaverConfig.builder().register(SAVER_TYPE_MEMORY, new MemorySaver()).build())
                .interruptBefore(NodeIds.AWAIT_ANSWER)
                .build());
    }

    /** 装配并编译：自定义 Saver / 中断点（测试注入或持久化 Saver 时使用） */
    public CompiledGraph assemble(CompileConfig compileConfig) throws GraphStateException {
        return buildStateGraph().compile(compileConfig);
    }

    /**
     * 统一条件边路由函数：读 {@code next_node}（节点代码决定，LLM 不决定图走向），
     * 缺失时兜底 END（快速失败到终态，避免静默卡死）。
     */
    private static AsyncEdgeAction router() {
        return edge_async(state -> state.value(StateKeys.NEXT_NODE, String.class).orElse(END));
    }
}
