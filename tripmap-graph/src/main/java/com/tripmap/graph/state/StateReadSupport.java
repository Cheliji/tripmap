package com.tripmap.graph.state;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * State 读取兜底（任务 3.12 中断恢复，设计说明书 §5/参考文档 §6）。
 *
 * <p>graph-core 的 checkpoint 序列化（Jackson）把 State 里的自定义载体类序列化后再反序列化时，
 * 若类型未注册会还原成 {@code HashMap}/{@code ArrayList}（引擎按 Object 反序列化），节点
 * {@code value(key, Class)} 强转会得到 Map 形态而非原类型。节点读 State 统一经本类兜底：
 * 已是目标类型直接返回，是 Map/List 则经 Jackson {@code convertValue} 按<b>声明类型</b>还原
 * （泛型如 {@code List<Long>} 走声明字段类型，元素类型正确）。</p>
 */
public final class StateReadSupport {

    /** 兜底 ObjectMapper：注册 JavaTimeModule 使 LocalDate/LocalTime 可转换 */
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    private StateReadSupport() {
    }

    /** 读单个载体（如 BackgroundSchema / ItineraryTimeline）；Map 形态自动转换 */
    public static <T> T read(OverAllState state, String key, Class<T> type) {
        Object value = raw(state, key);
        if (value == null) {
            return null;
        }
        if (type.isInstance(value)) {
            return type.cast(value);
        }
        if (value instanceof Map || value instanceof List) {
            return MAPPER.convertValue(value, type);
        }
        return null;
    }

    /** 读列表载体（如 List&lt;DayArrangeResult&gt;）；List&lt;Map&gt; 形态自动按元素类型转换 */
    public static <T> List<T> readList(OverAllState state, String key, Class<T> elementType) {
        Object value = raw(state, key);
        if (value == null) {
            return null;
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                return List.of();
            }
            if (elementType.isInstance(list.get(0))) {
                @SuppressWarnings("unchecked")
                List<T> typed = (List<T>) list;
                return typed;
            }
            JavaType listType = MAPPER.getTypeFactory().constructCollectionType(List.class, elementType);
            return MAPPER.convertValue(list, listType);
        }
        return null;
    }

    private static Object raw(OverAllState state, String key) {
        Optional<Object> raw = state.value(key);
        return raw.isEmpty() ? null : raw.get();
    }
}
