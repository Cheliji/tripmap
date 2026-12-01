package com.tripmap.graph.node.cluster;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.tripmap.common.exception.BizException;
import com.tripmap.common.result.ResultCode;
import com.tripmap.graph.state.BackgroundRules;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.FixHint;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.cluster.SpatialClusterTool;
import com.tripmap.tool.cluster.dto.ClusterInput;
import com.tripmap.tool.cluster.dto.ClusterOutput;
import com.tripmap.tool.cluster.dto.ForbiddenPair;
import com.tripmap.tool.poi.PoiSearchOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 聚类节点（任务 3.6.1，设计说明书 §6.2）。
 *
 * <p><b>职责</b>：纯代码节点（零 LLM 调用）——读 {@link StateKeys#BACKGROUND}（行程天数 k）
 * 与 {@link StateKeys#CANDIDATES}（3.5 精选候选，含必去钉住标记），调 2.5
 * {@link SpatialClusterTool}（CP-SAT 约束划分）产出簇划分，写 {@link StateKeys#CLUSTERS}。
 * 通勤矩阵不设独立节点、不进 State，由日内编排节点内按需调 2.4（见 3.7）。</p>
 *
 * <p><b>通勤禁配回切环接入（任务 2.5.9 / 设计说明书 §6.2）</b>：评测回退（§7.3 通勤问题 →
 * 聚类节点）时 {@link StateKeys#FIX_HINT}（type={@link FixHint#TYPE_FORBIDDEN_PAIRS}）携带
 * "同天但通勤超时"点对，本节点解析为 {@link ForbiddenPair} 禁配表注入 {@link ClusterInput}
 * 重解；提示消费后置空实例，防止同 threadId 复跑时旧提示被重复应用。</p>
 *
 * <p><b>不可行处理</b>：聚类工具抛 300002（n&lt;k / 锚组数&gt;k / 约束组合无解）时
 * 尽早回到对话环节告知用户（设计说明书 §6.2"不可行尽早拒绝"），文案走
 * {@link StateKeys#FILTER_REPLY}（规划可行性回复，与 3.5 共用），不编造结果。</p>
 */
public class ClusterNode implements NodeAction {

    private static final Logger log = LoggerFactory.getLogger(ClusterNode.class);

    /** 成功后的去向：日内编排节点（3.7 落地，图装配时注册同名节点） */
    public static final String NEXT_DAY_ARRANGE = "day_arrange";

    /** 规划不可行（300002）后回到对话环节（背景收集节点），带原因告知用户 */
    public static final String NEXT_DIALOGUE = "collect_background";

    private final SpatialClusterTool spatialClusterTool;

    public ClusterNode(SpatialClusterTool spatialClusterTool) {
        this.spatialClusterTool = spatialClusterTool;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) {
        BackgroundSchema background = readBackground(state);
        PoiSearchOutput candidates = readCandidates(state);
        if (background == null || background.getStartDate() == null || background.getEndDate() == null
                || candidates == null || candidates.getCandidates() == null
                || candidates.getCandidates().isEmpty()) {
            log.warn("聚类前置条件不满足（背景或候选缺失），路由回对话环节");
            return routeDialogue("出行信息不完整，麻烦重新确认一下出行背景～");
        }
        int days = BackgroundRules.dayCount(background);
        List<ForbiddenPair> forbiddenPairs = parseForbiddenPairs(state);
        log.info("聚类开始：候选={} 个，天数 k={}，禁配对={}",
                candidates.getCandidates().size(), days, forbiddenPairs);

        ClusterOutput output;
        try {
            output = spatialClusterTool.execute(ClusterInput.builder()
                    .candidates(candidates.getCandidates())
                    .days(days)
                    .forbiddenPairs(forbiddenPairs)
                    .build());
        } catch (BizException e) {
            // 不可行（n<k / 锚组数>k / 约束组合无解）尽早回对话环节告知用户（§6.2/§7.3），不编造结果
            if (e.getCode() == ResultCode.PLAN_INFEASIBLE.getCode()) {
                log.warn("聚类不可行，路由回对话环节：{}", e.getMessage());
                return routeDialogue(e.getMessage());
            }
            throw e;
        }

        log.info("聚类结束：{} 个簇（锚组 {} 个），路由 → {}",
                output.getClusters().size(), output.getAnchorGroupCount(), NEXT_DAY_ARRANGE);
        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.CLUSTERS, output);
        update.put(StateKeys.FILTER_REPLY, "");
        update.put(StateKeys.FIX_HINT, FixHint.none());   // 消费后置空，防复跑重复应用
        update.put(StateKeys.NEXT_NODE, NEXT_DAY_ARRANGE);
        return update;
    }

    // ===================== 内部实现 =====================

    /**
     * 解析回退修复提示中的禁配表（任务 2.5.9）：{@code "idA:idB"} → {@link ForbiddenPair}；
     * 格式非法项 warn 跳过（不阻塞主流程）；非禁配类型/无提示返回空表。
     */
    private List<ForbiddenPair> parseForbiddenPairs(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.FIX_HINT);
        if (raw.isEmpty() || raw.get() == null) {
            return List.of();
        }
        Object value = raw.get();
        if (!(value instanceof FixHint hint)) {
            log.warn("fix_hint 非 FixHint 形态（{}），按无修复提示处理", value.getClass().getName());
            return List.of();
        }
        if (!FixHint.TYPE_FORBIDDEN_PAIRS.equals(hint.getType())
                || hint.getForbiddenPairIds() == null || hint.getForbiddenPairIds().isEmpty()) {
            return List.of();
        }
        List<ForbiddenPair> pairs = new ArrayList<>();
        for (String item : hint.getForbiddenPairIds()) {
            try {
                String[] parts = item.split(":");
                pairs.add(ForbiddenPair.builder()
                        .firstPoiId(Long.parseLong(parts[0].trim()))
                        .secondPoiId(Long.parseLong(parts[1].trim()))
                        .build());
            } catch (RuntimeException e) {
                // 长度不足/非数字：格式非法，warn 跳过
                log.warn("禁配对格式非法（应为 \"idA:idB\"），已跳过：{}", item);
            }
        }
        return pairs;
    }

    /** 不可行/前置缺失：写可行性回复 + 路由回对话环节；fix_hint 一并置空（已消费） */
    private Map<String, Object> routeDialogue(String reply) {
        log.info("聚类节点路由 → {}：{}", NEXT_DIALOGUE, reply);
        Map<String, Object> update = new HashMap<>();
        update.put(StateKeys.FILTER_REPLY, reply);
        update.put(StateKeys.FIX_HINT, FixHint.none());
        update.put(StateKeys.NEXT_NODE, NEXT_DIALOGUE);
        return update;
    }

    /** 读背景：兼容引擎反序列化可能给出的 Map 形态 */
    private BackgroundSchema readBackground(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.BACKGROUND);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof BackgroundSchema background) {
            return background;
        }
        log.warn("background 非 BackgroundSchema 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }

    /** 读候选：兼容引擎反序列化可能给出的 Map 形态 */
    private PoiSearchOutput readCandidates(OverAllState state) {
        Optional<Object> raw = state.value(StateKeys.CANDIDATES);
        if (raw.isEmpty() || raw.get() == null) {
            return null;
        }
        Object value = raw.get();
        if (value instanceof PoiSearchOutput candidates) {
            return candidates;
        }
        log.warn("candidates 非 PoiSearchOutput 形态（{}），按缺失处理", value.getClass().getName());
        return null;
    }
}
