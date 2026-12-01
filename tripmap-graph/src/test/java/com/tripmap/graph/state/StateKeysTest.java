package com.tripmap.graph.state;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StateKeys 契约自检（任务 3.2.1）。
 *
 * <p>通过反射校验：① 共 16 个 key（8 引擎/IO + 8 业务结果；intent_reply 为任务 3.3 新增、
 * background_reply 为任务 3.4 新增、filter_reply 为任务 3.5 新增）；② 全非空且唯一；③ 均为 snake_case。
 * 断言负责机器校验，System.out 日志供人工 review（AGENTS.md 测试定规）。</p>
 */
class StateKeysTest {

    @Test
    void stateKeys_应满足16个唯一snakeCase契约() throws IllegalAccessException {
        List<String> keys = readStringConstants();
        int expected = 16; // 8 引擎/IO（含 3.3 intent_reply + 3.4 background_reply + 3.5 filter_reply）+ 8 业务结果（设计说明书 §5）

        // 唯一性
        Set<String> distinct = new HashSet<>(keys);
        // snake_case：全小写 + 下划线分隔，无连续下划线，不以数字开头
        boolean allSnake = keys.stream().allMatch(k -> k.matches("[a-z][a-z0-9]*(_[a-z0-9]+)*"));

        System.out.println("========== 全局 State key 契约自检 ==========");
        System.out.printf("%-14s | %-22s | %s%n", "key", "常量", "类别");
        System.out.println("---------------------------------------------");
        for (String k : keys) {
            System.out.printf("%-14s | %-22s | %s%n", k, constantNameOf(k), categoryOf(k));
        }
        System.out.println("---------------------------------------------");
        System.out.printf("key 总数 = %d（预期 %d）%n", keys.size(), expected);
        System.out.printf("唯一性   = %s（重复 %d 个）%n",
                distinct.size() == keys.size() ? "通过" : "失败", keys.size() - distinct.size());
        System.out.printf("snake_case = %s%n", allSnake ? "通过" : "失败");
        System.out.println("=============================================");

        assertEquals(expected, keys.size(), "State key 总数必须为 16，增减需同步设计说明书 §5");
        assertEquals(keys.size(), distinct.size(), "State key 不得重复");
        assertTrue(allSnake, "State key 必须为 snake_case");
    }

    /** 反射读取 StateKeys 中所有 public static final String 常量 */
    private List<String> readStringConstants() throws IllegalAccessException {
        List<String> keys = new ArrayList<>();
        for (Field f : StateKeys.class.getDeclaredFields()) {
            if (Modifier.isPublic(f.getModifiers())
                    && Modifier.isStatic(f.getModifiers())
                    && Modifier.isFinal(f.getModifiers())
                    && f.getType() == String.class) {
                keys.add((String) f.get(null));
            }
        }
        return keys;
    }

    /** key 值 -> Java 常量名（大写） */
    private String constantNameOf(String key) {
        return key.toUpperCase();
    }

    /** key -> 类别标签 */
    private String categoryOf(String key) {
        return switch (key) {
            case StateKeys.USER_INPUT, StateKeys.USER_ANSWER, StateKeys.NEXT_NODE,
                 StateKeys.RETRY_COUNT, StateKeys.FIX_HINT, StateKeys.INTENT_REPLY,
                 StateKeys.BACKGROUND_REPLY, StateKeys.FILTER_REPLY -> "① 引擎/IO";
            default -> "② 业务结果";
        };
    }
}
