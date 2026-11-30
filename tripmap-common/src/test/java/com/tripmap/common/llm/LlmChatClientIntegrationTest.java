package com.tripmap.common.llm;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LLM 真实外部调用集成测试（M3 任务 3.1.3）。
 *
 * <p>打 {@code @Tag("integration")}，父 POM surefire 默认排除，仅手动执行：
 * {@code mvn test -Dtest=LlmChatClientIntegrationTest "-Dtest.excluded.groups="}
 * 需先设置环境变量 {@code DEEPSEEK_API_KEY}（可选 {@code DEEPSEEK_BASE_URL}/{@code DEEPSEEK_MODEL}）。
 * 未配置密钥时跳过（assumeTrue），配置后发起真实网络调用。</p>
 *
 * <p>覆盖统一 ChatClient 的两条真实链路：文本补全（非 JSON 模式）与
 * 结构化输出（JSON Schema + ID 回库校验）。console 输出按 AGENTS.md 定规
 * 打印场景/输入/输出，可直接当演示看。</p>
 */
@Tag("integration")
class LlmChatClientIntegrationTest {

    /** 结构化输出契约（模拟候选筛选节点：选景点 + 天数 + 理由） */
    private static final String SCHEMA = """
            {
              "type": "object",
              "required": ["poiIds", "days"],
              "properties": {
                "poiIds": { "type": "array", "items": { "type": "string" } },
                "days":   { "type": "integer", "minimum": 1, "maximum": 7 },
                "reason": { "type": "string" }
              }
            }
            """;

    private static final String SYSTEM = "你是行程规划助手，只能从用户给出的候选清单中挑选景点，不得编造 ID。";
    private static final String USER = "候选清单：poi_001 灵隐寺 / poi_002 西湖 / poi_003 西溪湿地，请选 2 个，玩 3 天。";
    private static final List<String> WHITELIST = List.of("poi_001", "poi_002", "poi_003");

    record CandidatePick(List<String> poiIds, int days, String reason) {
    }

    private static LlmSupplierConfig deepseekConfig(boolean jsonMode) {
        return LlmSupplierConfig.builder()
                .supplier("DeepSeek")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .baseUrl(envOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com"))
                .model(envOrDefault("DEEPSEEK_MODEL", "deepseek-chat"))
                .jsonMode(jsonMode)
                .build();
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? defaultValue : value.trim();
    }

    private static void assumeKeyConfigured() {
        String apiKey = System.getenv("DEEPSEEK_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "未配置 DEEPSEEK_API_KEY，跳过真实 LLM 调用（手动执行集成测试前先注入密钥）");
    }

    @Test
    void 真实调用_文本对话补全() {
        assumeKeyConfigured();
        System.out.println("===== 集成场景：真实 DeepSeek 文本对话补全（非 JSON 模式） =====");
        ChatClient client = new OpenAiCompatibleChatClient(deepseekConfig(false));

        long start = System.nanoTime();
        ChatResponse response = client.chat(ChatContext.of(
                "你是杭州本地旅游助手，回答简洁、准确。",
                "请用一句话介绍杭州西湖，并说明它为什么值得去。"));
        long elapsed = (System.nanoTime() - start) / 1_000_000L;

        System.out.println("供应商/模型 : " + response.supplier() + " / " + response.model());
        System.out.println("耗时        : " + elapsed + " ms");
        System.out.println("模型回复    : " + response.content());

        assertNotNull(response.content(), "模型返回内容不应为 null");
        assertFalse(response.content().isBlank(), "模型返回内容不应为空");
        System.out.println("断言通过: 返回内容非空");
    }

    @Test
    void 真实调用_结构化输出与ID白名单校验() {
        assumeKeyConfigured();
        System.out.println("===== 集成场景：真实 DeepSeek 结构化输出 + JSON Schema + ID 回库校验 =====");
        ChatClient client = new OpenAiCompatibleChatClient(deepseekConfig(true));
        StructuredChatClient structured = new StructuredChatClient(client);
        StructuredOutputSpec<CandidatePick> spec = StructuredOutputSpec.<CandidatePick>builder()
                .jsonSchema(SCHEMA)
                .type(CandidatePick.class)
                .idExtractor(CandidatePick::poiIds)
                .idWhitelist(WHITELIST)
                .maxRetries(2)
                .build();

        System.out.println("系统提示    : " + SYSTEM);
        System.out.println("用户输入    : " + USER);
        System.out.println("ID 白名单   : " + WHITELIST);
        long start = System.nanoTime();
        CandidatePick pick = structured.chatStructured(SYSTEM, USER, spec);
        long elapsed = (System.nanoTime() - start) / 1_000_000L;

        System.out.println("耗时        : " + elapsed + " ms");
        System.out.println("结构化结果  : poiIds=" + pick.poiIds() + " days=" + pick.days() + " reason=" + pick.reason());

        assertNotNull(pick.poiIds(), "poiIds 不应为 null");
        assertTrue(pick.days() >= 1 && pick.days() <= 7, "days 应在 [1,7] 区间");
        assertTrue(WHITELIST.containsAll(pick.poiIds()),
                "输出中的每个 poiId 都必须来自候选清单（清单外 ID 直接拒绝）");
        System.out.println("断言通过: Schema 字段齐全、类型正确、ID 全部回库命中");
    }
}
