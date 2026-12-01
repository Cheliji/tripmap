package com.tripmap.graph.node.intent;

import lombok.Builder;
import lombok.Getter;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 意图校验配置（任务 3.3.2：城市白名单配置化）。
 *
 * <p>承载两类数据：</p>
 * <ul>
 *   <li><b>支持城市白名单</b>（含别名/拼音，统一归一化后比对）——代码裁决的唯一依据；</li>
 *   <li><b>知名城市关键词表</b>——仅作可选的省 Token 快速短路：输入显式命中表内城市
 *       且未提及任何支持城市时直接拒绝，跳过 LLM 调用。短路不承担识别准确率，
 *       漏判/误判都由 LLM 分类 + 代码白名单裁决兜底（设计说明书 §5 v1.6）。</li>
 * </ul>
 *
 * <p>装配期构建（后续接配置中心/环境变量），graph 模块零 Spring，经构造函数注入节点。</p>
 */
@Getter
@Builder
public class IntentCheckConfig {

    /** 支持城市白名单（已归一化：小写、无"市"后缀，含别名/拼音） */
    private final Set<String> supportedCities;

    /** 知名城市关键词（短路用，无需归一化，匹配前输入与词表统一小写） */
    private final List<String> shortCircuitCities;

    /**
     * MVP 默认配置：仅支持杭州（设计说明书 §3 试点城市）。
     *
     * @return 杭州单城白名单 + 国内知名城市短路词表
     */
    public static IntentCheckConfig mvpDefault() {
        return IntentCheckConfig.builder()
                .supportedCities(Set.of("杭州", "hangzhou"))
                .shortCircuitCities(List.of(
                        "北京", "beijing", "上海", "shanghai", "广州", "guangzhou", "深圳", "shenzhen",
                        "成都", "chengdu", "重庆", "chongqing", "西安", "xian", "苏州", "suzhou",
                        "南京", "nanjing", "武汉", "wuhan", "天津", "tianjin", "青岛", "qingdao",
                        "厦门", "xiamen", "三亚", "sanya", "昆明", "kunming", "长沙", "changsha",
                        "桂林", "guilin", "丽江", "lijiang", "贵阳", "guiyang", "郑州", "zhengzhou"))
                .build();
    }

    /**
     * 城市归一化：去空白、转小写、去尾部"市"后缀。
     * 归一化后 "杭州市"/"杭州"/"Hangzhou" 可同口径比对。
     */
    public static String normalize(String city) {
        if (city == null) {
            return "";
        }
        String c = city.trim().toLowerCase(Locale.ROOT);
        if (c.endsWith("市")) {
            c = c.substring(0, c.length() - 1);
        }
        return c;
    }

    /** 白名单裁决：城市（任意写法）是否属于支持城市 */
    public boolean isSupported(String city) {
        String normalized = normalize(city);
        return !normalized.isEmpty() && supportedCities.contains(normalized);
    }

    /**
     * 短路检测：输入显式命中知名城市且未提及任何支持城市时，返回命中的城市关键词；
     * 否则返回 null（交 LLM 分类）。
     *
     * <p>"我在北京，想去杭州玩"含支持城市"杭州"，不短路——避免出发地被误判为目的地。</p>
     */
    public String shortCircuitHit(String userInput) {
        String lower = userInput.toLowerCase(Locale.ROOT);
        for (String supported : supportedCities) {
            if (lower.contains(supported)) {
                return null;
            }
        }
        for (String city : shortCircuitCities) {
            if (lower.contains(city.toLowerCase(Locale.ROOT))) {
                return city;
            }
        }
        return null;
    }
}
