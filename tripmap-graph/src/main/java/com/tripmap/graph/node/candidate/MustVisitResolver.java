package com.tripmap.graph.node.candidate;

import com.tripmap.dal.entity.PoiEntity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 必去景点名称 → POI ID 解析（任务 3.5 前置，设计说明书 §12）。
 *
 * <p>背景 Schema 只存用户原话名称（{@code mustVisitSpots}），候选筛选节点在本地 POI 库
 * 内按名称解析为 POI ID 回填 {@code mustVisitPoiIds}，作为聚类锚点。纯函数、零 DB 依赖
 * （输入为已查询好的城市 POI 列表），便于单测。</p>
 *
 * <p>匹配口径（确定性）：先精确同名，再「名称互相包含」；多命中按 rating 降序 → id 升序
 * 取最优；无命中进入 unresolved 清单（交回对话环节，不静默丢弃）。</p>
 */
public final class MustVisitResolver {

    private MustVisitResolver() {
    }

    /**
     * 解析结果：名称 → POI ID（保持输入顺序）+ 无法解析的名称。
     */
    public record Resolution(Map<String, Long> resolved, List<String> unresolved) {
    }

    /**
     * 批量解析必去景点名称。
     *
     * @param names     用户原话名称列表（可含空白，跳过空串）
     * @param cityPois  该城市 status=1 的 POI 全量（供名称匹配；null/空视为无库）
     */
    public static Resolution resolve(List<String> names, List<PoiEntity> cityPois) {
        Map<String, Long> resolved = new LinkedHashMap<>();
        List<String> unresolved = new ArrayList<>();
        if (names == null || names.isEmpty()) {
            return new Resolution(resolved, unresolved);
        }
        List<PoiEntity> pois = cityPois == null ? List.of() : cityPois;
        for (String name : names) {
            String normalized = name == null ? "" : name.trim();
            if (normalized.isEmpty()) {
                continue;
            }
            Long id = resolveOne(normalized, pois);
            if (id != null) {
                resolved.put(normalized, id);
            } else {
                unresolved.add(normalized);
            }
        }
        return new Resolution(resolved, unresolved);
    }

    /** 单个名称解析：精确同名优先，其次包含匹配；多命中 rating 降序 → id 升序 */
    static Long resolveOne(String name, List<PoiEntity> pois) {
        List<PoiEntity> exact = pois.stream()
                .filter(p -> p.getName() != null && p.getName().trim().equals(name))
                .toList();
        if (!exact.isEmpty()) {
            return pick(exact);
        }
        List<PoiEntity> contains = pois.stream()
                .filter(p -> p.getName() != null
                        && (p.getName().contains(name) || name.contains(p.getName().trim())))
                .toList();
        return contains.isEmpty() ? null : pick(contains);
    }

    private static Long pick(List<PoiEntity> matches) {
        return matches.stream()
                .sorted(Comparator.comparing(
                                (PoiEntity p) -> p.getRating() == null
                                        ? BigDecimal.valueOf(-1) : p.getRating(),
                                Comparator.reverseOrder())
                        .thenComparing(PoiEntity::getId))
                .map(PoiEntity::getId)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }
}
