package com.tripmap.graph.llm;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PromptStore 单测：classpath 加载、分节解析、占位符替换、缺 key 快速失败。
 */
class PromptStoreTest {

    @Test
    void 默认加载classpath的promptsMd_应含意图分类两节() {
        PromptStore store = new PromptStore();
        System.out.println("========== PromptStore 默认加载 ==========");
        System.out.printf("%-30s | %s%n", "可用 key", store.all().keySet());
        assertTrue(store.all().containsKey(PromptKeys.INTENT_CLASSIFY));
        assertTrue(store.all().containsKey(PromptKeys.INTENT_CLASSIFY_SCHEMA));
        // 六类意图定义与 few-shot 均在 prompt 内
        String prompt = store.get(PromptKeys.INTENT_CLASSIFY);
        for (IntentTypeName t : IntentTypeName.values()) {
            assertTrue(prompt.contains(t.name()), "prompt 缺少意图定义：" + t);
        }
        System.out.printf("%-30s | %s%n", "intent.classify 长度", prompt.length());
    }

    @Test
    void 占位符替换_支持城市注入() {
        PromptStore store = new PromptStore();
        String prompt = store.get(PromptKeys.INTENT_CLASSIFY, Map.of("supportedCities", "杭州"));
        System.out.println("========== 占位符替换 ==========");
        System.out.printf("%-30s | %s%n", "注入后首行", prompt.lines().findFirst().orElse(""));
        assertTrue(prompt.contains("杭州"));
        assertTrue(!prompt.contains("{supportedCities}"), "占位符应被替换");
    }

    @Test
    void 缺key_应快速失败并列出可用key() {
        PromptStore store = new PromptStore();
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> store.get("not.exist"));
        System.out.println("========== 缺 key 快速失败 ==========");
        System.out.printf("%-30s | %s%n", "异常消息", e.getMessage());
        assertTrue(e.getMessage().contains("not.exist"));
    }

    @Test
    void 解析_忽略文件头注释_节内容去空白() {
        String content = "# 文件头\n> 注释\n\n## [a]\n你好 {name}\n\n## [b]\n世界\n";
        Map<String, String> parsed = PromptStore.parse(content);
        System.out.println("========== 分节解析 ==========");
        parsed.forEach((k, v) -> System.out.printf("%-30s | %s%n", k, v.replace("\n", "\\n")));
        assertEquals(2, parsed.size());
        assertEquals("你好 {name}", parsed.get("a"));
        assertEquals("世界", parsed.get("b"));
    }

    /** 仅用于遍历六类枚举名（避免测试依赖 node 包枚举的细节） */
    private enum IntentTypeName {
        PLAN_SUPPORTED, CITY_UNSUPPORTED, MODIFY_PLAN, SYSTEM_META, TRAVEL_QA, IRRELEVANT
    }
}
