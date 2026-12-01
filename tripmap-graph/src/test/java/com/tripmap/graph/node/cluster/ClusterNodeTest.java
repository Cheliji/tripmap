package com.tripmap.graph.node.cluster;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.tripmap.common.exception.BizException;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.FixHint;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.cluster.SpatialClusterTool;
import com.tripmap.tool.cluster.dto.ClusterInput;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.DayCluster;
import com.tripmap.tool.cluster.dto.ForbiddenPair;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.poi.PoiSearchOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 聚类节点单测（任务 3.6.1）。
 *
 * <p>SpatialClusterTool 走 Mockito 桩（CP-SAT 模型本身已由 2.5.11 真实数据测试覆盖），
 * 本类只验证编排侧契约：ClusterInput 装配（天数/禁配表）、不可行回对话、State 读写。
 * 按 AGENTS.md 定规输出人读日志。</p>
 */
class ClusterNodeTest {

    private SpatialClusterTool clusterTool;
    private ClusterNode node;

    @BeforeEach
    void setUp() {
        clusterTool = mock(SpatialClusterTool.class);
        node = new ClusterNode(clusterTool);
    }

    private BackgroundSchema background(int days) {
        LocalDate start = LocalDate.parse("2026-12-05");
        return BackgroundSchema.builder()
                .adults(2)
                .city("杭州")
                .startDate(start)
                .endDate(start.plusDays(days - 1L))
                .budget(new BigDecimal("5000"))
                .build();
    }

    private List<PoiCandidate> candidates(int n) {
        return java.util.stream.IntStream.rangeClosed(1, n)
                .mapToObj(i -> PoiCandidate.builder()
                        .id((long) i).name("景点" + i).category("自然风光")
                        .rating(new BigDecimal("4.5"))
                        .build())
                .toList();
    }

    private ClusterOutput clusterOutput(int k) {
        List<DayCluster> clusters = java.util.stream.IntStream.rangeClosed(1, k)
                .mapToObj(i -> DayCluster.builder()
                        .clusterSeq(i)
                        .points(List.of(PoiCandidate.builder().id((long) i).name("景点" + i).build()))
                        .anchored(false)
                        .build())
                .toList();
        return ClusterOutput.builder().clusters(clusters).days(k).anchorGroupCount(0).build();
    }

    private OverAllState stateOf(BackgroundSchema background, PoiSearchOutput candidates, FixHint fixHint) {
        Map<String, Object> data = new HashMap<>();
        if (background != null) {
            data.put(StateKeys.BACKGROUND, background);
        }
        if (candidates != null) {
            data.put(StateKeys.CANDIDATES, candidates);
        }
        if (fixHint != null) {
            data.put(StateKeys.FIX_HINT, fixHint);
        }
        return new OverAllState(data);
    }

    @Test
    void 正常划分_装配天数与候选_写簇结果并路由日内编排() {
        System.out.println("""
                
                ========== 场景：聚类节点 happy path —— 6 候选 × 3 天 ==========""");
        List<PoiCandidate> pool = candidates(6);
        PoiSearchOutput searchOutput = PoiSearchOutput.builder()
                .candidates(pool).poolSize(6).poolExhausted(false).mustVisitConflicts(List.of()).build();
        when(clusterTool.execute(any())).thenReturn(clusterOutput(3));

        Map<String, Object> update = node.apply(stateOf(background(3), searchOutput, null));

        ArgumentCaptor<ClusterInput> captor = ArgumentCaptor.forClass(ClusterInput.class);
        verify(clusterTool).execute(captor.capture());
        ClusterInput input = captor.getValue();
        System.out.printf("  装配 ClusterInput：days=%d，候选数=%d，禁配对=%s%n",
                input.getDays(), input.getCandidates().size(), input.getForbiddenPairs());
        System.out.printf("  next_node    = %s%n", update.get(StateKeys.NEXT_NODE));
        ClusterOutput out = (ClusterOutput) update.get(StateKeys.CLUSTERS);
        System.out.printf("  clusters     = %s%n", out.getClusters().stream().map(DayCluster::getClusterSeq).toList());
        System.out.printf("  filter_reply = '%s'（置空防残留）%n", update.get(StateKeys.FILTER_REPLY));
        FixHint cleared = (FixHint) update.get(StateKeys.FIX_HINT);
        System.out.printf("  fix_hint     = type:%s（消费后置空实例）%n", cleared.getType());

        assertEquals(3, input.getDays(), "行程 3 天 → k=3");
        assertEquals(6, input.getCandidates().size());
        assertTrue(input.getForbiddenPairs().isEmpty(), "无 fix_hint 时禁配表为空");
        assertEquals(ClusterNode.NEXT_DAY_ARRANGE, update.get(StateKeys.NEXT_NODE));
        assertNotNull(update.get(StateKeys.CLUSTERS));
        assertEquals("", update.get(StateKeys.FILTER_REPLY));
        assertEquals(FixHint.none().getType(), cleared.getType(), "fix_hint 消费后应置空实例");
    }

    @Test
    void 评测回退禁配表_forbiddenPairs解析注入_格式非法项跳过() {
        System.out.println("""
                
                ========== 场景：通勤禁配回切环 —— fix_hint 携带禁配对回灌重解（2.5.9） ==========""");
        PoiSearchOutput searchOutput = PoiSearchOutput.builder()
                .candidates(candidates(6)).poolSize(6).poolExhausted(false).mustVisitConflicts(List.of()).build();
        FixHint hint = FixHint.builder()
                .type(FixHint.TYPE_FORBIDDEN_PAIRS)
                .forbiddenPairIds(List.of("1:4", " 2 : 5 ", "格式非法", "3"))
                .build();
        when(clusterTool.execute(any())).thenReturn(clusterOutput(3));

        Map<String, Object> update = node.apply(stateOf(background(3), searchOutput, hint));

        ArgumentCaptor<ClusterInput> captor = ArgumentCaptor.forClass(ClusterInput.class);
        verify(clusterTool).execute(captor.capture());
        List<ForbiddenPair> pairs = captor.getValue().getForbiddenPairs();
        System.out.printf("  输入禁配串   = %s%n", hint.getForbiddenPairIds());
        System.out.printf("  解析后禁配对 = %s（预期 2 对：1:4、2:5；非法项跳过）%n",
                pairs.stream().map(p -> p.getFirstPoiId() + ":" + p.getSecondPoiId()).toList());
        System.out.printf("  next_node    = %s%n", update.get(StateKeys.NEXT_NODE));

        assertEquals(2, pairs.size());
        assertEquals(1L, pairs.get(0).getFirstPoiId());
        assertEquals(4L, pairs.get(0).getSecondPoiId());
        assertEquals(2L, pairs.get(1).getFirstPoiId());
        assertEquals(5L, pairs.get(1).getSecondPoiId());
        assertEquals(ClusterNode.NEXT_DAY_ARRANGE, update.get(StateKeys.NEXT_NODE));
        FixHint cleared = (FixHint) update.get(StateKeys.FIX_HINT);
        assertTrue(cleared.getType() == null, "消费后 fix_hint 置空");
    }

    @Test
    void 聚类不可行300002_带原因回对话环节() {
        System.out.println("""
                
                ========== 场景：聚类不可行（锚组数 > 天数）→ 300002 回对话环节 ==========""");
        PoiSearchOutput searchOutput = PoiSearchOutput.builder()
                .candidates(candidates(6)).poolSize(6).poolExhausted(false).mustVisitConflicts(List.of()).build();
        when(clusterTool.execute(any())).thenThrow(new BizException(
                ResultCode.PLAN_INFEASIBLE.getCode(),
                "必去景点归并后共 4 组，超过行程天数 3：每组各占一天，无法安排，请减少必去景点或增加天数"));

        Map<String, Object> update = node.apply(stateOf(background(3), searchOutput, null));

        System.out.printf("  next_node    = %s%n", update.get(StateKeys.NEXT_NODE));
        System.out.printf("  filter_reply = %s%n", update.get(StateKeys.FILTER_REPLY));
        System.out.printf("  clusters     = %s（未产出）%n", update.get(StateKeys.CLUSTERS));

        assertEquals(ClusterNode.NEXT_DIALOGUE, update.get(StateKeys.NEXT_NODE));
        assertTrue(((String) update.get(StateKeys.FILTER_REPLY)).contains("超过行程天数"));
        assertTrue(update.get(StateKeys.CLUSTERS) == null, "不可行时不产出簇结果");
    }

    @Test
    void 前置缺失_候选为空_路由回对话且不调工具() {
        System.out.println("""
                
                ========== 场景：前置缺失 —— 候选清单为空，防御性回对话（不调聚类工具） ==========""");
        PoiSearchOutput empty = PoiSearchOutput.builder()
                .candidates(List.of()).poolSize(0).poolExhausted(true).mustVisitConflicts(List.of()).build();

        Map<String, Object> update = node.apply(stateOf(background(3), empty, null));

        System.out.printf("  next_node    = %s%n", update.get(StateKeys.NEXT_NODE));
        System.out.printf("  filter_reply = %s%n", update.get(StateKeys.FILTER_REPLY));

        assertEquals(ClusterNode.NEXT_DIALOGUE, update.get(StateKeys.NEXT_NODE));
        verify(clusterTool, never()).execute(any());
    }
}
