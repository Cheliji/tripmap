package com.tripmap.graph.node.eval;

import com.tripmap.dal.entity.PoiEntity;
import com.tripmap.dal.mapper.PoiMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 实体存在性校验的数据库实现（任务 3.11.1 校验 #5，设计说明书 §7.1）。
 *
 * <p>一次 {@code selectBatchIds} 取回实体，按 {@code status=1}（正常）过滤；
 * 不存在/闭园/下架的 ID 不出现在返回集合中，由硬校验判为违例
 * （与 2.2.1 检索硬过滤同口径：{@code status} 必须等于正常值）。</p>
 */
public class PoiMapperExistenceChecker implements PoiExistenceChecker {

    private static final Logger log = LoggerFactory.getLogger(PoiMapperExistenceChecker.class);

    /** poi.status：正常（与 PoiSearchTool 硬过滤同口径） */
    static final int STATUS_NORMAL = 1;

    private final PoiMapper poiMapper;

    public PoiMapperExistenceChecker(PoiMapper poiMapper) {
        this.poiMapper = poiMapper;
    }

    @Override
    public Set<Long> findNormalPoiIds(Collection<Long> poiIds) {
        if (poiIds == null || poiIds.isEmpty()) {
            return Set.of();
        }
        List<Long> ids = poiIds.stream().filter(id -> id != null).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<PoiEntity> entities = poiMapper.selectBatchIds(ids);
        Set<Long> normal = entities == null ? new LinkedHashSet<>() : entities.stream()
                .filter(e -> e.getId() != null && e.getStatus() != null && e.getStatus() == STATUS_NORMAL)
                .map(PoiEntity::getId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (normal.size() != ids.size()) {
            log.warn("实体存在性：查询 {} 个 POI，正常状态 {} 个，缺失/异常 {} 个：{}",
                    ids.size(), normal.size(), ids.size() - normal.size(),
                    ids.stream().filter(id -> !normal.contains(id)).toList());
        }
        return normal;
    }
}
