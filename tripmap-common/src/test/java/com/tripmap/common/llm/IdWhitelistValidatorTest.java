package com.tripmap.common.llm;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ID 回库校验工具单测（M3 任务 3.1.3）
 *
 * <p>纯函数边界：正常通过 / 清单外拒绝 / null 与空集合语义。</p>
 */
class IdWhitelistValidatorTest {

    private static final List<String> WHITELIST = List.of("poi_001", "poi_002", "poi_003");

    @Test
    void 全部合法返回空表且不抛异常() {
        System.out.println("===== 场景：全部 ID 合法 =====");
        List<String> offenders = IdWhitelistValidator.findOffenders(List.of("poi_001", "poi_002"), WHITELIST);
        System.out.println("输入=[poi_001, poi_002] 白名单=" + WHITELIST + " → 违规=" + offenders);
        assertTrue(offenders.isEmpty());
        assertDoesNotThrow(() -> IdWhitelistValidator.assertAllInWhitelist(List.of("poi_001"), WHITELIST));
    }

    @Test
    void 清单外ID被找出且去重保序() {
        System.out.println("===== 场景：混入幻觉 ID（含重复），应去重保序找出 =====");
        List<String> offenders = IdWhitelistValidator.findOffenders(
                List.of("poi_001", "poi_9527", "poi_9527", "poi_8888"), WHITELIST);
        System.out.println("输入=[poi_001, poi_9527, poi_9527, poi_8888] → 违规=" + offenders);
        assertEquals(List.of("poi_9527", "poi_8888"), offenders);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> IdWhitelistValidator.assertAllInWhitelist(List.of("poi_9527"), WHITELIST));
        System.out.println("assertAllInWhitelist 抛出: " + e.getMessage());
        assertTrue(e.getMessage().contains("poi_9527"), "异常消息应列出违规 ID");
    }

    @Test
    void 空输入与无白名单语义() {
        System.out.println("===== 场景：null/空集合边界语义 =====");
        System.out.println("ids=null → 通过；ids=空 → 通过；whitelist=null → 本节点无白名单约束，通过");
        assertTrue(IdWhitelistValidator.findOffenders(null, WHITELIST).isEmpty());
        assertTrue(IdWhitelistValidator.findOffenders(List.of(), WHITELIST).isEmpty());
        assertTrue(IdWhitelistValidator.findOffenders(List.of("anything"), null).isEmpty());
        assertDoesNotThrow(() -> IdWhitelistValidator.assertAllInWhitelist(null, WHITELIST));
    }
}
