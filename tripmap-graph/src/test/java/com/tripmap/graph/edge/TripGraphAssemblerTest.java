package com.tripmap.graph.edge;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.tripmap.common.exception.ExternalApiException;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.eval.EvalRoute;
import com.tripmap.graph.state.FixHint;
import com.tripmap.graph.state.StateKeys;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 编排主图装配器单测（任务 3.12.1）。
 *
 * <p>用「记录型桩节点」验证图拓扑与条件边路由（拒绝分支 R1 / 对话中断环 / 评测回退环），
 * 不依赖真实 LLM / 数据库 / 外部 API（节点自身业务逻辑已由各自单测覆盖）。覆盖：</p>
 * <ol>
 *   <li>拒绝分支 R1：意图校验拒绝 → END，不进入下游；</li>
 *   <li>全链路直通：背景→候选→聚类→日内编排→日期→时间线→攻略→评测→END 九节点按序执行；</li>
 *   <li>中断/恢复（3.4.3/3.4.4）：背景未完备 → 停在 await_answer，注入 user_answer 后续跑至完备；</li>
 *   <li>候选筛选冲突 / 聚类不可行 → 回到对话等待（中断点）；</li>
 *   <li>评测回退路由：通勤问题 → cluster 重解，二次评测通过后 END，回退环终止；</li>
 *   <li>失败注入（3.12.3）：节点抛 ExternalApiException 原样冒泡，不被吞、不死循环。</li>
 * </ol>
 */
class TripGraphAssemblerTest {

    /** 线程安全的执行轨迹（node_async 可能在异步线程执行） */
    private static List<String> newTrace() {
        return Collections.synchronizedList(new ArrayList<>());
    }

    /** 固定输出桩节点：记录一次执行，返回指定状态增量 */
    private static NodeAction stub(String name, List<String> trace, Map<String, Object> output) {
        return state -> {
            trace.add(name);
            return output;
        };
    }

    /** 直通主链上「恒前进」的桩节点（记录执行，next_node 指向下一站） */
    private static NodeAction forward(String name, List<String> trace, String nextNode) {
        return stub(name, trace, Map.of(StateKeys.NEXT_NODE, nextNode));
    }

    /** 装配器：九节点全用桩（记录轨迹） */
    private CompiledGraph assemble(List<String> trace, NodeAction intent, NodeAction background,
                                   NodeAction candidate, NodeAction cluster, NodeAction eval) throws GraphStateException {
        return new TripGraphAssembler(
                intent,
                background,
                candidate,
                cluster,
                forward("day_arrange", trace, NodeIds.DATE_ARRANGE),
                forward("date_arrange", trace, NodeIds.TIMELINE),
                forward("timeline", trace, NodeIds.GUIDE),
                forward("guide", trace, NodeIds.EVAL),
                eval).assemble();
    }

    private static RunnableConfig config(String threadId) {
        return RunnableConfig.builder().threadId(threadId).build();
    }

    // ===================== 1. 拒绝分支 R1 =====================

    @Test
    void 意图校验拒绝_应直接END不进入下游() throws Exception {
        List<String> trace = newTrace();
        NodeAction intent = stub("intent_check", trace,
                Map.of(StateKeys.NEXT_NODE, END, StateKeys.INTENT_REPLY, "目前只支持杭州哦"));
        CompiledGraph graph = assemble(trace, intent,
                forward("collect_background", trace, NodeIds.FILTER_CANDIDATES),
                forward("filter_candidates", trace, NodeIds.CLUSTER),
                forward("cluster", trace, NodeIds.DAY_ARRANGE),
                forward("eval", trace, END));

        OverAllState result = graph.call(Map.of(StateKeys.USER_INPUT, "北京五日游"), config("t-r1")).orElseThrow();

        System.out.println("========== 3.12 图路由：拒绝分支 R1 ==========");
        System.out.println("执行轨迹 = " + trace);
        System.out.println("intent_reply = " + result.value(StateKeys.INTENT_REPLY, String.class).orElse(""));
        System.out.println("==============================================");

        assertEquals(List.of("intent_check"), trace, "拒绝后不得进入下游节点");
        assertEquals("目前只支持杭州哦", result.value(StateKeys.INTENT_REPLY, String.class).orElse(null));
    }

    // ===================== 2. 全链路直通 =====================

    @Test
    void 全链路直通_九节点按序执行至END() throws Exception {
        List<String> trace = newTrace();
        NodeAction eval = stub("eval", trace, Map.of(StateKeys.NEXT_NODE, END, StateKeys.EVAL, "通过"));
        CompiledGraph graph = assemble(trace,
                forward("intent_check", trace, NodeIds.COLLECT_BACKGROUND),
                forward("collect_background", trace, NodeIds.FILTER_CANDIDATES),
                forward("filter_candidates", trace, NodeIds.CLUSTER),
                forward("cluster", trace, NodeIds.DAY_ARRANGE),
                eval);

        OverAllState result = graph.call(Map.of(StateKeys.USER_INPUT, "杭州三日游"), config("t-happy")).orElseThrow();

        System.out.println("========== 3.12 图路由：全链路直通 ==========");
        System.out.println("执行轨迹 = " + trace);
        System.out.println("eval = " + result.value(StateKeys.EVAL, Object.class).orElse(null));
        System.out.println("============================================");

        assertEquals(List.of("intent_check", "collect_background", "filter_candidates", "cluster",
                        "day_arrange", "date_arrange", "timeline", "guide", "eval"),
                trace, "直通主链九节点必须按依赖顺序执行");
        assertEquals("通过", result.value(StateKeys.EVAL, String.class).orElse(null));
    }

    // ===================== 3. 中断/恢复（3.4.3/3.4.4） =====================

    @Test
    void 背景未完备_应停在awaitAnswer_注入回答后恢复至END() throws Exception {
        List<String> trace = newTrace();
        AtomicInteger bgCalls = new AtomicInteger();
        NodeAction background = state -> {
            int n = bgCalls.incrementAndGet();
            trace.add("collect_background#" + n);
            if (n == 1) {
                // 首轮：背景未完备 → 追问，路由回「对话等待」
                return Map.of(StateKeys.NEXT_NODE, NodeIds.COLLECT_BACKGROUND,
                        StateKeys.BACKGROUND_REPLY, "请问出行日期和预算？",
                        StateKeys.USER_ANSWER, "");
            }
            // 恢复轮：读到注入的 user_answer → 背景完备，放行候选筛选
            String answer = state.value(StateKeys.USER_ANSWER, String.class).orElse("");
            trace.add("answer=" + answer);
            return Map.of(StateKeys.NEXT_NODE, NodeIds.FILTER_CANDIDATES,
                    StateKeys.BACKGROUND_REPLY, "", StateKeys.USER_ANSWER, "");
        };
        CompiledGraph graph = assemble(trace,
                forward("intent_check", trace, NodeIds.COLLECT_BACKGROUND),
                background,
                forward("filter_candidates", trace, NodeIds.CLUSTER),
                forward("cluster", trace, NodeIds.DAY_ARRANGE),
                forward("eval", trace, END));

        RunnableConfig cfg = config("t-interrupt");
        graph.call(Map.of(StateKeys.USER_INPUT, "杭州三日游"), cfg);

        System.out.println("========== 3.12 图路由：中断/恢复（3.4.3/3.4.4） ==========");
        System.out.println("首轮执行轨迹 = " + trace);
        System.out.println("首轮 next 节点 = " + graph.getState(cfg).next());
        System.out.println("首轮 background_reply = " + graph.getState(cfg).state()
                .value(StateKeys.BACKGROUND_REPLY, String.class).orElse(""));
        System.out.println("------------------------------------------------------");

        // ① 断言停在对话等待中断点
        assertEquals(NodeIds.AWAIT_ANSWER, graph.getState(cfg).next(), "背景未完备必须停在 await_answer 中断点");
        assertEquals("请问出行日期和预算？",
                graph.getState(cfg).state().value(StateKeys.BACKGROUND_REPLY, String.class).orElse(null));
        assertEquals(List.of("intent_check", "collect_background#1"), trace, "首轮只应执行意图校验 + 背景收集");

        // ② 注入用户回答并恢复（1.0.0.4：resume + HumanFeedback 注入 user_answer）
        graph.resume(new OverAllState.HumanFeedback(
                Map.of(StateKeys.USER_ANSWER, "12月5日到7日，预算3000"), null), cfg);

        System.out.println("恢复后执行轨迹 = " + trace);
        System.out.println("恢复后 next 节点 = " + graph.getState(cfg).next());
        System.out.println("恢复后 background_reply = " + graph.getState(cfg).state()
                .value(StateKeys.BACKGROUND_REPLY, String.class).orElse(""));
        System.out.println("======================================================");

        // ③ 恢复后背景收集消费了 user_answer 并放行到下游，最终 END
        assertTrue(trace.contains("collect_background#2"), "恢复后背景收集节点应再次执行");
        assertTrue(trace.contains("answer=12月5日到7日，预算3000"), "背景收集节点应消费注入的 user_answer");
        assertTrue(trace.contains("eval"), "恢复后应跑完下游至评测节点");
        assertEquals("", graph.getState(cfg).state().value(StateKeys.BACKGROUND_REPLY, String.class).orElse(null),
                "背景完备后 background_reply 应清空");
    }

    // ===================== 4. 候选筛选冲突 / 聚类不可行 → 对话等待 =====================

    @Test
    void 候选筛选冲突与聚类不可行_均应回到对话等待中断点() throws Exception {
        List<String> trace = newTrace();
        // 候选筛选：必去景点冲突 → 回对话；第二次（用户改需求后）放行聚类
        AtomicInteger candidateCalls = new AtomicInteger();
        NodeAction candidate = state -> {
            int n = candidateCalls.incrementAndGet();
            trace.add("filter_candidates#" + n);
            if (n == 1) {
                return Map.of(StateKeys.NEXT_NODE, NodeIds.COLLECT_BACKGROUND,
                        StateKeys.FILTER_REPLY, "必去景点「某馆」闭馆，请调整");
            }
            return Map.of(StateKeys.NEXT_NODE, NodeIds.CLUSTER, StateKeys.FILTER_REPLY, "");
        };
        // 聚类：不可行 → 回对话；第二次（用户改需求后）放行日内编排
        AtomicInteger clusterCalls = new AtomicInteger();
        NodeAction cluster = state -> {
            int n = clusterCalls.incrementAndGet();
            trace.add("cluster#" + n);
            if (n == 1) {
                return Map.of(StateKeys.NEXT_NODE, NodeIds.COLLECT_BACKGROUND,
                        StateKeys.FILTER_REPLY, "候选点太少，无法拆成 3 天");
            }
            return Map.of(StateKeys.NEXT_NODE, NodeIds.DAY_ARRANGE, StateKeys.FILTER_REPLY, "");
        };
        // 背景收集：恒定「已完备」放行候选筛选（模拟用户已确认背景）
        NodeAction background = forward("collect_background", trace, NodeIds.FILTER_CANDIDATES);

        CompiledGraph graph = assemble(trace,
                forward("intent_check", trace, NodeIds.COLLECT_BACKGROUND),
                background, candidate, cluster,
                forward("eval", trace, END));

        RunnableConfig cfg = config("t-dialogue");
        graph.call(Map.of(StateKeys.USER_INPUT, "杭州三日游"), cfg);

        System.out.println("========== 3.12 图路由：候选冲突/聚类不可行回对话 ==========");
        System.out.println("首轮执行轨迹 = " + trace);
        System.out.println("首轮 next 节点 = " + graph.getState(cfg).next());
        System.out.println("首轮 filter_reply = " + graph.getState(cfg).state()
                .value(StateKeys.FILTER_REPLY, String.class).orElse(""));
        System.out.println("---------------------------------------------------------");

        assertEquals(NodeIds.AWAIT_ANSWER, graph.getState(cfg).next(), "候选冲突必须回到对话等待中断点");
        assertEquals("必去景点「某馆」闭馆，请调整",
                graph.getState(cfg).state().value(StateKeys.FILTER_REPLY, String.class).orElse(null));

        // 注入用户调整后的回答，恢复后候选筛选放行、聚类第一次（不可行）再次回对话
        graph.resume(new OverAllState.HumanFeedback(
                Map.of(StateKeys.USER_ANSWER, "去掉这个必去景点"), null), cfg);
        System.out.println("第二轮 next 节点 = " + graph.getState(cfg).next());
        System.out.println("第二轮 filter_reply = " + graph.getState(cfg).state()
                .value(StateKeys.FILTER_REPLY, String.class).orElse(""));
        assertEquals(NodeIds.AWAIT_ANSWER, graph.getState(cfg).next(), "聚类不可行也应回到对话等待中断点");
        assertEquals("候选点太少，无法拆成 3 天",
                graph.getState(cfg).state().value(StateKeys.FILTER_REPLY, String.class).orElse(null));

        // 再注入回答，聚类放行 → 全链路收尾
        graph.resume(new OverAllState.HumanFeedback(
                Map.of(StateKeys.USER_ANSWER, "改成2天"), null), cfg);
        System.out.println("第三轮 next 节点 = " + graph.getState(cfg).next());
        assertTrue(trace.contains("eval"), "恢复后应跑完下游至评测节点");
        assertEquals("", graph.getState(cfg).state().value(StateKeys.FILTER_REPLY, String.class).orElse(null),
                "聚类放行后 filter_reply 应清空");
        System.out.println("=========================================================");
    }

    // ===================== 5. 评测回退路由 =====================

    @Test
    void 评测通勤问题_应回cluster重解_二次通过后END() throws Exception {
        List<String> trace = newTrace();
        AtomicInteger clusterCalls = new AtomicInteger();
        NodeAction cluster = state -> {
            int n = clusterCalls.incrementAndGet();
            trace.add("cluster#" + n);
            return Map.of(StateKeys.NEXT_NODE, NodeIds.DAY_ARRANGE);
        };
        AtomicInteger evalCalls = new AtomicInteger();
        NodeAction eval = state -> {
            int n = evalCalls.incrementAndGet();
            trace.add("eval#" + n);
            if (n == 1) {
                // 通勤问题 → 回聚类重解（带禁配对修复依据）
                return Map.of(StateKeys.NEXT_NODE, EvalRoute.CLUSTER.getNodeId(),
                        StateKeys.FIX_HINT, FixHint.builder()
                                .type(FixHint.TYPE_FORBIDDEN_PAIRS)
                                .forbiddenPairIds(List.of("101:102")).build(),
                        StateKeys.RETRY_COUNT, 1);
            }
            return Map.of(StateKeys.NEXT_NODE, END, StateKeys.EVAL, "通过");
        };
        CompiledGraph graph = assemble(trace,
                forward("intent_check", trace, NodeIds.COLLECT_BACKGROUND),
                forward("collect_background", trace, NodeIds.FILTER_CANDIDATES),
                forward("filter_candidates", trace, NodeIds.CLUSTER),
                cluster, eval);

        OverAllState result = graph.call(Map.of(StateKeys.USER_INPUT, "杭州三日游"), config("t-eval-fallback")).orElseThrow();

        System.out.println("========== 3.12 图路由：评测回退（通勤 → cluster） ==========");
        System.out.println("执行轨迹 = " + trace);
        System.out.println("cluster 执行次数 = " + clusterCalls.get());
        System.out.println("eval = " + result.value(StateKeys.EVAL, String.class).orElse(null));
        System.out.println("==============================================================");

        assertEquals(2, clusterCalls.get(), "通勤问题必须回聚类重解一次");
        assertEquals(2, evalCalls.get(), "评测应执行两次（一次判回退、一次判通过）");
        assertEquals("通过", result.value(StateKeys.EVAL, String.class).orElse(null));
        // 回退环终止：最终 next_node = END（无死循环）
        assertEquals(END, result.value(StateKeys.NEXT_NODE, String.class).orElse(null));
    }

    // ===================== 6. 失败注入（3.12.3） =====================

    @Test
    void 节点抛外部异常_应原样冒泡不吞不循环() throws Exception {
        List<String> trace = newTrace();
        // 模拟天气/高德外部服务不可用：日内编排节点抛 ExternalApiException（400001 高德）
        NodeAction dayArrange = state -> {
            trace.add("day_arrange");
            throw new ExternalApiException(ResultCode.EXTERNAL_AMAP.getCode(), "高德超配额", "高德", true);
        };
        NodeAction eval = forward("eval", trace, END);
        CompiledGraph graph = new TripGraphAssembler(
                forward("intent_check", trace, NodeIds.COLLECT_BACKGROUND),
                forward("collect_background", trace, NodeIds.FILTER_CANDIDATES),
                forward("filter_candidates", trace, NodeIds.CLUSTER),
                forward("cluster", trace, NodeIds.DAY_ARRANGE),
                dayArrange,
                forward("date_arrange", trace, NodeIds.TIMELINE),
                forward("timeline", trace, NodeIds.GUIDE),
                forward("guide", trace, NodeIds.EVAL),
                eval).assemble();

        System.out.println("========== 3.12 失败注入：外部 API 异常冒泡 ==========");
        ExternalApiException ex = assertThrows(ExternalApiException.class, () ->
                graph.call(Map.of(StateKeys.USER_INPUT, "杭州三日游"), config("t-fail")));
        System.out.println("执行轨迹 = " + trace);
        System.out.println("冒泡异常 = " + ex.getCode() + " / " + ex.getMessage());
        System.out.println("=======================================================");

        assertEquals(ResultCode.EXTERNAL_AMAP.getCode(), ex.getCode(), "外部异常必须原样冒泡（不降级吞掉）");
        assertNotNull(trace, "执行轨迹应保留到失败点");
        assertTrue(trace.indexOf("day_arrange") > trace.indexOf("cluster"), "应顺序执行到日内编排才失败");
        // 失败后不进入下游节点
        assertTrue(!trace.contains("date_arrange") && !trace.contains("eval"), "失败后不得继续执行下游节点");
    }
}
