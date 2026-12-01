package com.tripmap.tool.poi;

import com.tripmap.dal.entity.PoiEntity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 必去景点名称 → POI ID 解析（任务 2.2.2 前置，设计说明书 §12）。
 *
 * <p>检索工具按必去名称做<b>定向查询</b>（city + name 模糊匹配，只命中少量行，不扫全城），
 * 再把命中集交给本类做「精确同名优先 → 包含匹配 → rating 降序 → id 升序」的确定性裁决，
 * 避免编排层再发一次全城查询。纯函数、零 DB 依赖，便于单测。</p>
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
     * @param names          用户原话名称列表（可含空白，跳过空串）
     * @param nameMatchedPois 定向查询命中的 POI 集（city + name 模糊匹配结果；null/空视为无库）
     */
    public static Resolution resolve(List<String> names, List<PoiEntity> nameMatchedPois) {
        Map<String, Long> resolved = new LinkedHashMap<>();
        List<String> unresolved = new ArrayList<>();
        if (names == null || names.isEmpty()) {
            return new Resolution(resolved, unresolved);
        }
        List<PoiEntity> pois = nameMatchedPois == null ? List.of() : nameMatchedPois;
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
