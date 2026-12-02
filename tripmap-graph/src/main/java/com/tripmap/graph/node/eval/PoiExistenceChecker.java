package com.tripmap.graph.node.eval;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 实体存在性校验端口（任务 3.11.1 校验 #5，设计说明书 §7.1）。
 *
 * <p>评测节点需要确认"时间线里的 POI ID 都在库且状态正常"；graph 模块零 Spring，
 * 故以接口注入（装配层在 3.12 注入 {@link PoiMapperExistenceChecker}，单测注入桩实现）。
 * 硬校验纯函数本身不查库，只消费这里返回的 ID 集合（{@code graph.eval.HardChecks}）。</p>
 */
public interface PoiExistenceChecker {

    /**
     * 查询给定 ID 中"在库且状态正常"的子集。
     *
     * @param poiIds 待查 ID（可能为空）
     * @return 正常状态的 POI ID 集合（不存在的 ID 不出现在结果中）
     */
    Set<Long> findNormalPoiIds(Collection<Long> poiIds);

    /**
     * 离线/单测场景的放行实现：不查库，按"全部存在"返回。
     *
     * <p>仅供无数据库的单元测试与离线演练使用，装配层禁止注入此实现。</p>
     */
    static PoiExistenceChecker passAll() {
        return poiIds -> poiIds == null ? Set.of() : new LinkedHashSet<>(poiIds);
    }
}
