package com.tripmap.graph.node.candidate;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.ChatContext;
import com.tripmap.common.llm.ChatMessage;
import com.tripmap.common.llm.ChatResponse;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.dal.entity.PoiEntity;
import com.tripmap.dal.mapper.PoiMapper;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.state.BackgroundSchema;
import com.tripmap.graph.state.StateKeys;
import com.tripmap.tool.poi.PoiCandidate;
import com.tripmap.tool.poi.PoiSearchOutput;
import com.tripmap.tool.poi.PoiSearchTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 候选筛选节点单测（任务 3.5.4：预检命中闭馆日、ID 越界拒绝两条异常路径 + 完整串联 happy path）。
 *
 * <p>Mapper / PoiSearchTool 走 Mockito 桩（无真实 DB、无真实外部调用）；LLM 走
 * FakeChatClient 按「最后一轮 user 消息」返回预置 JSON。按 AGENTS.md 定规输出人读日志。</p>
 */
class CandidateFilterNodeTest {

    /** 周一闭馆、其余日开放的标准样例（2026-12-07 为周一） */
    private static final String MONDAY_CLOSED = """
            {"mon":[],"tue":[{"open":"09:00","close":"17:00"}],"wed":[{"open":"09:00","close":"17:00"}],
            "thu":[{"open":"09:00","close":"17:00"}],"fri":[{"open":"09:00","close":"17:00"}],
            "sat":[{"open":"09:00","close":"17:00"}],"sun":[{"open":"09:00","close":"17:00"}]}""";

    /** 按最后一条 user 消息分派响应的假客户端（happy path 需区分「偏好解析」与「精筛」两轮） */
    static class FakeChatClient implements ChatClient {
        private final AtomicInteger calls = new AtomicInteger();
        private final String pickJson;
        private final String prefJson;

        FakeChatClient(String pickJson, String prefJson) {
            this.pickJson = pickJson;
            this.prefJson = prefJson;
        }

        @Override
        public ChatResponse chat(ChatContext context) {
            calls.incrementAndGet();
            String user = context.messages().stream()
                    .filter(m -> m.role() == ChatMessage.Role.USER)
                    .reduce((first, second) -> second)
                    .map(ChatMessage::content).orElse("");
            // 精筛轮的 user 消息含候选清单；否则为偏好解析轮
            String json = user.contains("候选清单") ? pickJson : prefJson;
            return new ChatResponse(json, "fake", "fake-model");
        }

        @Override
        public String supplier() {
            return "fake";
        }

        @Override
        public String model() {
            return "fake-model";
        }
    }

    private PoiMapper poiMapper;
    private PoiSearchTool poiSearchTool;
    private FakeChatClient fakeClient;
    private CandidateFilterNode node;

    @BeforeEach
    void setUp() {
        poiMapper = mock(PoiMapper.class);
        poiSearchTool = mock(PoiSearchTool.class);
    }

    private CandidateFilterNode newNode(String pickJson, String prefJson) {
        fakeClient = new FakeChatClient(pickJson, prefJson);
        return new CandidateFilterNode(new StructuredChatClient(fakeClient),
                new PromptStore(), poiSearchTool, poiMapper);
    }

    private BackgroundSchema background(LocalDate start, LocalDate end, List<String> mustVisit,
                                        List<String> preferences, Integer children) {
        return BackgroundSchema.builder()
                .adults(2)
                .children(children)
                .elders(null)
                .city("杭州")
                .startDate(start)
                .endDate(end)
                .budget(new BigDecimal("5000"))
                .preferences(preferences)
                .mustVisitSpots(mustVisit)
                .build();
    }

    private PoiEntity poi(long id, String name, String openHours) {
        return PoiEntity.builder()
                .id(id).name(name).city("杭州").status(1)
                .rating(new BigDecimal("4.6"))
                .openHours(openHours)
                .build();
    }

    private PoiCandidate candidate(long id, String name, String category, String tagsJson) {
        return PoiCandidate.builder()
                .id(id).name(name).category(category)
                .tags(tagsJson == null ? List.of() : List.of(tagsJson.split("、")))
                .rating(new BigDecimal("4.6"))
                .ticketPrice(BigDecimal.ZERO)
                .suggestDuration(120)
                .brief("简介-" + name)
                .build();
    }

    private PoiSearchOutput searchOutput(List<PoiCandidate> candidates) {
        return PoiSearchOutput.builder()
                .candidates(candidates)
                .poolSize(candidates.size())
                .poolExhausted(false)
                .mustVisitConflictIds(List.of())
                .build();
    }

    private Map<String, Object> run(CandidateFilterNode n, BackgroundSchema bg) {
        Map<String, Object> update = n.apply(new OverAllState(Map.of(StateKeys.BACKGROUND, bg)));
        System.out.printf("  next_node     = %s%n", update.get(StateKeys.NEXT_NODE));
        System.out.printf("  filter_reply  = %s%n", update.get(StateKeys.FILTER_REPLY));
        PoiSearchOutput out = (PoiSearchOutput) update.get(StateKeys.CANDIDATES);
        System.out.printf("  candidates    = %s%n", out == null ? "(未产出)" :
                out.getCandidates().stream().map(PoiCandidate::getId).toList());
        return update;
    }

    @Test
    void 闭馆日预检命中_必去景点周一闭馆_回对话且零LLM调用() {
        System.out.println("""
                
                ========== 场景：必去组合可行性预检（3.5.3）—— 灵隐寺周一闭馆，行程仅周一 ==========""");
        // 灵隐寺周一闭馆；行程 2026-12-07（周一）单日
        when(poiMapper.selectList(any())).thenReturn(List.of(poi(1L, "灵隐寺", MONDAY_CLOSED)));
        node = newNode("{}", "{}");
        BackgroundSchema bg = background(LocalDate.parse("2026-12-07"), LocalDate.parse("2026-12-07"),
                List.of("灵隐寺"), null, null);

        Map<String, Object> update = run(node, bg);

        assertEquals(CandidateFilterNode.NEXT_DIALOGUE, update.get(StateKeys.NEXT_NODE), "应回到对话环节");
        String reply = (String) update.get(StateKeys.FILTER_REPLY);
        assertTrue(reply.contains("灵隐寺") && reply.contains("闭馆"), "回复应说明闭馆原因，实际：" + reply);
        assertEquals(0, fakeClient.calls.get(), "预检命中应零 LLM 调用（尽早回对话）");
        verify(poiSearchTool, never()).execute(any());
        BackgroundSchema written = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(List.of(1L), written.getMustVisitPoiIds(), "应回填已解析的必去 ID（供后续重试复用）");
    }

    @Test
    void 精筛ID越界_拒绝重试一次仍失败_确定性截断前五() {
        System.out.println("""
                
                ========== 场景：LLM 精筛 ID 越界（3.5.2）—— 清单外 ID 拒绝重试一次仍失败 → 截断 ==========""");
        when(poiMapper.selectList(any())).thenReturn(List.of());
        // 8 个候选，1 天行程 → 精筛 N=5；LLM 恒输出清单外 ID 99999
        List<PoiCandidate> pool = List.of(
                candidate(101L, "西湖", "名胜自然", "湖景、城市地标"),
                candidate(102L, "灵隐寺", "宗教场所", "古建筑、文化深度"),
                candidate(103L, "雷峰塔", "人文古迹", "古建筑、湖景"),
                candidate(104L, "西溪湿地", "名胜自然", "亲水、小众"),
                candidate(105L, "河坊街", "商圈街区", "美食聚集、购物餐饮"),
                candidate(106L, "良渚博物院", "文博展馆", "展馆陈列、文化深度"),
                candidate(107L, "杭州乐园", "亲子游乐", "亲子、高体力"),
                candidate(108L, "城市阳台", "城市广场", "城市地标、夜景"));
        when(poiSearchTool.execute(any())).thenReturn(searchOutput(pool));
        node = newNode("{\"poiIds\":[99999]}", "{}");
        BackgroundSchema bg = background(LocalDate.parse("2026-12-07"), LocalDate.parse("2026-12-07"),
                null, null, null);

        Map<String, Object> update = run(node, bg);

        assertEquals(CandidateFilterNode.NEXT_CLUSTER, update.get(StateKeys.NEXT_NODE), "截断兜底后应正常前进");
        assertEquals("", update.get(StateKeys.FILTER_REPLY));
        assertEquals(2, fakeClient.calls.get(), "清单外 ID 应拒绝并重试一次（共 2 次调用）");
        PoiSearchOutput out = (PoiSearchOutput) update.get(StateKeys.CANDIDATES);
        assertEquals(List.of(101L, 102L, 103L, 104L, 105L),
                out.getCandidates().stream().map(PoiCandidate::getId).toList(),
                "重试耗尽后应确定性截断前 N 个候选（score 降序）");
    }

    @Test
    void 完整串联_偏好解析加精筛_必去钉头_成功路由聚类() {
        System.out.println("""
                
                ========== 场景：完整串联（3.5.1）—— 偏好解析 → 召回 → LLM 精筛（含必去钉头） ==========""");
        // 西湖为必去（解析为 id=101）；LLM 精筛输出含必去 + 4 个普通候选
        when(poiMapper.selectList(any())).thenReturn(List.of(poi(101L, "西湖", null)));
        List<PoiCandidate> pool = List.of(
                candidate(101L, "西湖", "名胜自然", "湖景、城市地标"),
                candidate(102L, "灵隐寺", "宗教场所", "古建筑、文化深度"),
                candidate(103L, "雷峰塔", "人文古迹", "古建筑、湖景"),
                candidate(104L, "西溪湿地", "名胜自然", "亲水、小众"),
                candidate(105L, "河坊街", "商圈街区", "美食聚集、购物餐饮"),
                candidate(106L, "良渚博物院", "文博展馆", "展馆陈列、文化深度"));
        when(poiSearchTool.execute(any())).thenReturn(searchOutput(pool));
        // 精筛（LLM 把必去 101 放在中段，代码应钉到头部）
        node = newNode("{\"poiIds\":[103,101,106,102,104]}",
                "{\"tagWeights\":{\"文化深度\":4,\"小众\":2},\"categoryWeights\":{\"宗教场所\":3,\"文博展馆\":4}}");
        BackgroundSchema bg = background(LocalDate.parse("2026-12-07"), LocalDate.parse("2026-12-07"),
                List.of("西湖"), List.of("历史文化"), null);

        Map<String, Object> update = run(node, bg);

        assertEquals(CandidateFilterNode.NEXT_CLUSTER, update.get(StateKeys.NEXT_NODE));
        assertEquals("", update.get(StateKeys.FILTER_REPLY));
        assertEquals(2, fakeClient.calls.get(), "偏好解析 + 精筛各一次 LLM 调用（无重试）");
        PoiSearchOutput out = (PoiSearchOutput) update.get(StateKeys.CANDIDATES);
        List<Long> ids = out.getCandidates().stream().map(PoiCandidate::getId).toList();
        assertEquals(List.of(101L, 103L, 106L, 102L, 104L), ids, "必去 101 应钉头，其余按 LLM 顺序");
        assertEquals(5, ids.size(), "1 天行程 → N=5");
        BackgroundSchema written = (BackgroundSchema) update.get(StateKeys.BACKGROUND);
        assertEquals(List.of(101L), written.getMustVisitPoiIds(), "必去 ID 应回填作聚类锚点");
    }
}
