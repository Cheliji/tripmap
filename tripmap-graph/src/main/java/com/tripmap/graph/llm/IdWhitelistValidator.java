package com.tripmap.graph.llm;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * ID 回库校验工具（M3 任务 3.1.2，设计说明书 §6.3「约束与校验」）
 *
 * <p>AGENTS.md 核心原则"事实全部来自工具，LLM 只做编排不造事实"在输出侧的强制执行点：
 * LLM 输出中的事实性 ID（poiId 等）必须能在上游工具给出的候选清单中对上号；
 * 清单外 ID 是幻觉产物，直接拒绝，禁止流入下游聚类/时间线/攻略——否则
 * "几何正确性由算法保证"的根基即告崩塌。</p>
 *
 * <p>纯函数、零状态，各节点可独立调用；{@link StructuredChatClient} 内部亦复用本类。</p>
 */
public final class IdWhitelistValidator {

    private IdWhitelistValidator() {
    }

    /**
     * 找出清单外 ID（去重，保持出现顺序）。
     *
     * @param ids       待校验 ID（从 LLM 输出中提取）；null/空视为无 ID 引用，返回空表
     * @param whitelist 合法 ID 白名单（上游工具候选清单）；null 表示本节点无白名单约束，返回空表
     * @return 清单外 ID 列表；空表 = 校验通过
     */
    public static List<String> findOffenders(Collection<String> ids, Collection<String> whitelist) {
        if (ids == null || ids.isEmpty() || whitelist == null) {
            return List.of();
        }
        Set<String> legal = new HashSet<>(whitelist);
        return ids.stream()
                .filter(Objects::nonNull)
                .filter(id -> !legal.contains(id))
                .distinct()
                .toList();
    }

    /**
     * 断言全部 ID 均在白名单内，清单外 ID 直接拒绝。
     *
     * @throws IllegalArgumentException 存在清单外 ID 时抛出，消息列出全部违规 ID
     */
    public static void assertAllInWhitelist(Collection<String> ids, Collection<String> whitelist) {
        List<String> offenders = findOffenders(ids, whitelist);
        if (!offenders.isEmpty()) {
            throw new IllegalArgumentException(
                    "LLM 输出包含清单外 ID（幻觉引用，直接拒绝，设计说明书 §6.3）: " + offenders);
        }
    }
}
