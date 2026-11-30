package com.tripmap.graph.state;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 攻略内容载体（任务 3.7 定稿字段，设计说明书 §5 攻略生成节点）。
 *
 * <p>State key：{@link StateKeys#GUIDE}。攻略按已定顺序叙述、禁增删调换景点；
 * 城市概览/注意事项全部来自联网搜索并强制引用来源；是评测「攻略可读性」
 * 的手递手，非持久化副本（评测通过后投影到 session_message.result + SSE 流式）。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GuideContent {

    /** 攻略全文（按已定顺序叙述） */
    private String text;

    /** 引用来源列表（联网搜索，无来源事实句已删除） */
    private List<String> sources;

    // TODO 3.7：城市概览/注意事项/天气注入文案的结构化拆分（按需）
}
