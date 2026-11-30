package com.tripmap.graph.state;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * StateGraph 最小 demo（任务 3.2.1 依赖冒烟，参考文档 §8 要求）。
 *
 * <p>目的：首次引入 graph-core 1.0.0.4（方案 B：Spring Boot 3.3.5 + Spring Framework 6.1.14）
 * 后，跑通 START→单节点→END，验证依赖可用、API 签名（call / value / node_async）与
 * 运行时无类加载冲突。该 demo 的实际 API 用法已按 1.0.0.4 源码 javap 核对，
 * 与参考文档 §8 差异见测试下方注释。</p>
 */
class StateGraphSmokeTest {

    @Test
    void 最小图_start_echo节点_end_应回写greeting() throws Exception {
        // 节点：读 user_input，写回 greeting（节点返回 Map 即状态增量）
        NodeAction echo = state -> {
            String input = state.value("user_input", String.class).orElse("");
            return Map.of("greeting", "你好，" + input);
        };

        StateGraph graph = new StateGraph()
                .addNode("echo", node_async(echo));
        graph.addEdge(START, "echo");
        graph.addEdge("echo", END);

        CompiledGraph compiled = graph.compile();
        Map<String, Object> initial = Map.of("user_input", "世界");
        OverAllState result = compiled.call(initial).orElseThrow();

        System.out.println("========== StateGraph 最小 demo（依赖冒烟） ==========");
        System.out.printf("%-12s | %s%n", "user_input", "世界");
        System.out.printf("%-12s | %s%n", "greeting", result.value("greeting", String.class).orElse("(缺失)"));
        System.out.println("=====================================================");

        assertEquals("你好，世界", result.value("greeting", String.class).orElse(null));
    }
}
