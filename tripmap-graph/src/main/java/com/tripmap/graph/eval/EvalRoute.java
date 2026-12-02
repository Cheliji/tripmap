package com.tripmap.graph.eval;

/**
 * 评测回退目标节点（任务 3.11.3，设计说明书 §7.3）。
 *
 * <p>节点 id 与图装配时注册的节点名一一对应（3.12 接线时按此字符串连边）；
 * 路由由代码决定，LLM 输出的问题清单只提供"修什么"，不决定"回哪个节点"。</p>
 */
public enum EvalRoute {

    /** 候选筛选节点：重选景点（预算超支 / 启用替补 / 偏好不匹配） */
    CANDIDATE_FILTER("filter_candidates"),

    /** 空间聚类节点：注入通勤禁配对重解（通勤超时） */
    CLUSTER("cluster"),

    /** 时间线组装节点：压缩节奏 / 裁尾（节奏不合理） */
    TIMELINE("timeline"),

    /** 攻略生成节点：重写表达（攻略可读性） */
    GUIDE("guide");

    private final String nodeId;

    EvalRoute(String nodeId) {
        this.nodeId = nodeId;
    }

    public String getNodeId() {
        return nodeId;
    }
}
