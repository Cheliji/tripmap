package com.tripmap.graph.node.background;

import com.tripmap.graph.state.BackgroundField;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 背景收集追问文案（任务 3.4.2）。
 *
 * <p>文案分工：<b>自然语言追问优先由 LLM 在同一次结构化调用中给出</b>（见 prompts.md
 * {@code background.extract} 的 question 字段）；本类只提供<b>确定性兜底</b>——
 * LLM 没给追问、或代码校验发现取值被丢弃（日期已过、预算越界、城市不支持等）时，
 * 保证用户永远能收到一条可读的追问，不出现「既不开问也不前进」的静默死循环。</p>
 *
 * <p>前端组件化（M4）时把同一份 {@link BackgroundField} 缺失清单渲染成控件即可，
 * 节点核心不需要改动。</p>
 */
public final class BackgroundReplies {

    /** 非必填项的顺带提示 */
    public static final String OPTIONAL_HINT = "如果有偏好（比如历史文化、自然、亲子、美食）或非去不可的地方，也可以一起说～";

    private BackgroundReplies() {
    }

    /** 按缺失清单拼一句模板追问 */
    public static String ask(List<BackgroundField> missing) {
        if (missing == null || missing.isEmpty()) {
            return OPTIONAL_HINT;
        }
        String labels = missing.stream().map(BackgroundField::getLabel).collect(Collectors.joining("、"));
        return "为了帮你排行程，还想确认一下" + labels + "。" + OPTIONAL_HINT;
    }

    /**
     * 组合最终追问文案：代码侧校验说明（若有，如「日期已过」）+ LLM 自然语言追问（若有）+
     * 模板兜底（LLM 没给时）。
     *
     * @param llmQuestion LLM 给出的追问，可为 null/空
     * @param missing     代码判定的缺失必填字段
     * @param notes       本轮被代码丢弃的抽取值说明（可为空）
     */
    public static String compose(String llmQuestion, List<BackgroundField> missing, List<String> notes) {
        StringBuilder sb = new StringBuilder();
        if (notes != null && !notes.isEmpty()) {
            sb.append(String.join("；", notes)).append("。");
        }
        if (llmQuestion != null && !llmQuestion.isBlank()) {
            sb.append(llmQuestion.trim());
        } else if (missing != null && !missing.isEmpty()) {
            sb.append(ask(missing));
        } else if (sb.isEmpty()) {
            sb.append(OPTIONAL_HINT);
        }
        return sb.toString();
    }
}
