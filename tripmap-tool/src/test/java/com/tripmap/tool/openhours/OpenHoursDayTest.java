package com.tripmap.tool.openhours;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;

import static com.tripmap.tool.openhours.OpenHoursDay.Status.CLOSED;
import static com.tripmap.tool.openhours.OpenHoursDay.Status.OPEN;
import static com.tripmap.tool.openhours.OpenHoursDay.Status.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * open_hours 按星期读取三态的单测（3.5.3 闭馆日预检的底层工具）。
 *
 * <p>按 AGENTS.md 定规输出人读日志：三态判定与「整段窗口每天闭馆」判定均可直接核对。</p>
 */
class OpenHoursDayTest {

    /** 周一闭馆、其余日开放的标准样例 */
    private static final String MONDAY_CLOSED = """
            {"mon":[],"tue":[{"open":"09:00","close":"17:00"}],"wed":[{"open":"09:00","close":"17:00"}],
            "thu":[{"open":"09:00","close":"17:00"}],"fri":[{"open":"09:00","close":"17:00"}],
            "sat":[{"open":"09:00","close":"17:00"}],"sun":[{"open":"09:00","close":"17:00"}]}""";

    @Test
    void 三态读取_空数组闭馆_时段开放_null与空白为未知() {
        System.out.println("""
                
                ========== 场景：open_hours 按星期读取三态 ==========""");
        String allClosed = """
                {"mon":[],"tue":[],"wed":[],"thu":[],"fri":[],"sat":[],"sun":[]}""";
        String partialNull = """
                {"mon":null,"tue":[{"open":"09:00","close":"17:00"}],"wed":[],"thu":null,"fri":null,"sat":null,"sun":null}""";

        System.out.printf("  样例（周一闭馆）→ 周一=%s（预期 CLOSED）%n", OpenHoursDay.statusOf(MONDAY_CLOSED, DayOfWeek.MONDAY));
        System.out.printf("  样例（周一闭馆）→ 周二=%s（预期 OPEN）%n", OpenHoursDay.statusOf(MONDAY_CLOSED, DayOfWeek.TUESDAY));
        System.out.printf("  全闭馆         → 周日=%s（预期 CLOSED）%n", OpenHoursDay.statusOf(allClosed, DayOfWeek.SUNDAY));
        System.out.printf("  某天 null      → 周一=%s（预期 UNKNOWN）%n", OpenHoursDay.statusOf(partialNull, DayOfWeek.MONDAY));
        System.out.printf("  某天 []        → 周三=%s（预期 CLOSED）%n", OpenHoursDay.statusOf(partialNull, DayOfWeek.WEDNESDAY));
        System.out.printf("  整列空白       → 周一=%s（预期 UNKNOWN）%n", OpenHoursDay.statusOf("  ", DayOfWeek.MONDAY));
        System.out.printf("  null           → 周一=%s（预期 UNKNOWN）%n", OpenHoursDay.statusOf(null, DayOfWeek.MONDAY));

        assertEquals(CLOSED, OpenHoursDay.statusOf(MONDAY_CLOSED, DayOfWeek.MONDAY));
        assertEquals(OPEN, OpenHoursDay.statusOf(MONDAY_CLOSED, DayOfWeek.TUESDAY));
        assertEquals(CLOSED, OpenHoursDay.statusOf(allClosed, DayOfWeek.SUNDAY));
        assertEquals(UNKNOWN, OpenHoursDay.statusOf(partialNull, DayOfWeek.MONDAY));
        assertEquals(CLOSED, OpenHoursDay.statusOf(partialNull, DayOfWeek.WEDNESDAY));
        assertEquals(UNKNOWN, OpenHoursDay.statusOf("  ", DayOfWeek.MONDAY));
        assertEquals(UNKNOWN, OpenHoursDay.statusOf(null, DayOfWeek.MONDAY));
    }

    @Test
    void 开放时段读取_时段列表_闭馆空表_未知为null() {
        System.out.println("""
                
                ========== 场景：open_hours 按星期读取时段列表（3.7 prompt 素材） ==========""");
        String multiSpan = """
                {"mon":[{"open":"09:00","close":"12:00"},{"open":"13:00","close":"17:00"}],
                "tue":[],"wed":null,"thu":[{"open":"08:00","close":"18:00"}],"fri":null,"sat":null,"sun":null}""";

        System.out.printf("  多时段（周一）   → %s（预期 [09:00-12:00, 13:00-17:00]）%n",
                OpenHoursDay.windowsOf(multiSpan, DayOfWeek.MONDAY));
        System.out.printf("  闭馆（周二 []）  → %s（预期空列表）%n", OpenHoursDay.windowsOf(multiSpan, DayOfWeek.TUESDAY));
        System.out.printf("  未知（周三 null）→ %s（预期 null）%n", OpenHoursDay.windowsOf(multiSpan, DayOfWeek.WEDNESDAY));
        System.out.printf("  单时段（周四）   → %s（预期 [08:00-18:00]）%n",
                OpenHoursDay.windowsOf(multiSpan, DayOfWeek.THURSDAY));
        System.out.printf("  整列空白         → %s（预期 null）%n", OpenHoursDay.windowsOf("  ", DayOfWeek.MONDAY));
        System.out.printf("  JSON 非法        → %s（预期 null）%n", OpenHoursDay.windowsOf("not-json", DayOfWeek.MONDAY));

        assertEquals(java.util.List.of("09:00-12:00", "13:00-17:00"),
                OpenHoursDay.windowsOf(multiSpan, DayOfWeek.MONDAY));
        assertTrue(OpenHoursDay.windowsOf(multiSpan, DayOfWeek.TUESDAY).isEmpty(), "闭馆日应返回空列表");
        assertNull(OpenHoursDay.windowsOf(multiSpan, DayOfWeek.WEDNESDAY), "某天 null 应按未知返回 null");
        assertEquals(java.util.List.of("08:00-18:00"), OpenHoursDay.windowsOf(multiSpan, DayOfWeek.THURSDAY));
        assertNull(OpenHoursDay.windowsOf("  ", DayOfWeek.MONDAY));
        assertNull(OpenHoursDay.windowsOf("not-json", DayOfWeek.MONDAY));
    }

    @Test
    void 整段窗口每天闭馆_单日闭馆命中_多日含开放日不命中() {
        System.out.println("""
                
                ========== 场景：closedEveryDay 整段窗口判定（3.5.3 闭馆日预检） ==========""");
        // 2026-12-07 是周一（闭馆），12-08 是周二（开放）
        LocalDate monday = LocalDate.parse("2026-12-07");
        LocalDate tuesday = LocalDate.parse("2026-12-08");

        boolean singleClosed = OpenHoursDay.closedEveryDay(MONDAY_CLOSED, monday, monday);
        boolean multiHasOpen = OpenHoursDay.closedEveryDay(MONDAY_CLOSED, monday, tuesday);
        boolean unknownPasses = OpenHoursDay.closedEveryDay(null, monday, monday);

        System.out.printf("  周一闭馆样例 + 行程仅周一(12-07)     → %s（预期 true，命中闭馆日）%n", singleClosed);
        System.out.printf("  周一闭馆样例 + 行程周一~周二(12-07~08) → %s（预期 false，周二开放可安排）%n", multiHasOpen);
        System.out.printf("  open_hours=null + 行程仅周一          → %s（预期 false，未知不阻断）%n", unknownPasses);

        assertTrue(singleClosed, "单日行程且该日闭馆应命中");
        assertFalse(multiHasOpen, "多日行程含开放日不应命中");
        assertFalse(unknownPasses, "open_hours 未知不应构成闭馆冲突");
    }
}
