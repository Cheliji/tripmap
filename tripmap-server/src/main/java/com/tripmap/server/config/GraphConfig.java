package com.tripmap.server.config;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.AgentStateFactory;
import com.tripmap.common.llm.ChatClient;
import com.tripmap.common.llm.StructuredChatClient;
import com.tripmap.dal.mapper.PoiMapper;
import com.tripmap.graph.edge.TripGraphAssembler;
import com.tripmap.graph.eval.EvalConfig;
import com.tripmap.graph.llm.PromptStore;
import com.tripmap.graph.node.arrange.ClusterDayArranger;
import com.tripmap.graph.node.arrange.DayArrangeNode;
import com.tripmap.graph.node.background.BackgroundCollectNode;
import com.tripmap.graph.node.candidate.CandidateFilterNode;
import com.tripmap.graph.node.cluster.ClusterNode;
import com.tripmap.graph.node.date.DateArrangeNode;
import com.tripmap.graph.node.eval.EvalNode;
import com.tripmap.graph.node.eval.PoiExistenceChecker;
import com.tripmap.graph.node.eval.PoiMapperExistenceChecker;
import com.tripmap.graph.node.eval.SoftScoreJudge;
import com.tripmap.graph.node.guide.GuideConfig;
import com.tripmap.graph.node.guide.GuideMaterialCollector;
import com.tripmap.graph.node.guide.GuideNode;
import com.tripmap.graph.node.intent.IntentCheckConfig;
import com.tripmap.graph.node.intent.IntentCheckNode;
import com.tripmap.graph.node.timeline.TimelineConfig;
import com.tripmap.graph.node.timeline.TimelineNode;
import com.tripmap.tool.cluster.SpatialClusterTool;
import com.tripmap.tool.commute.CommuteMatrixTool;
import com.tripmap.tool.commute.CommuteMode;
import com.tripmap.tool.poi.PoiSearchTool;
import com.tripmap.tool.search.WebSearchTool;
import com.tripmap.tool.weather.WeatherQueryTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 编排主图装配（M3 任务 3.12，全链路联调）。
 *
 * <p>把 tripmap-graph 的九个节点用真实工具/LLM 实例化并装配成可执行的
 * {@link CompiledGraph} Bean（唯一装配入口，graph 模块零 Spring）。节点全为普通类
 * （构造注入），工具层 Bean 由 tripmap-tool 的 {@code @Component} 提供，LLM 由
 * {@link LlmConfig} 提供的 {@link ChatClient} Bean 提供。</p>
 *
 * <p>口径：通勤方式公交（MVP 游客市内主方式，与硬校验 #4 同口径）；config 取 MVP
 * 默认值（后续可经 yml 覆写）；攻略流式接收端暂用 {@code GuideTokenSink.NOOP}
 * （SSE 接入留待 M4 4.2，攻略全文由终态 State 承担）。</p>
 */
@Configuration
public class GraphConfig {

    private static final Logger log = LoggerFactory.getLogger(GraphConfig.class);

    @Bean
    public CompiledGraph tripGraph(ChatClient chatClient,
                                   PoiSearchTool poiSearchTool,
                                   SpatialClusterTool spatialClusterTool,
                                   CommuteMatrixTool commuteMatrixTool,
                                   WeatherQueryTool weatherQueryTool,
                                   WebSearchTool webSearchTool,
                                   PoiMapper poiMapper) {
        PromptStore promptStore = new PromptStore();
        StructuredChatClient structured = new StructuredChatClient(chatClient);
        IntentCheckConfig intentConfig = IntentCheckConfig.mvpDefault();
        TimelineConfig timelineConfig = TimelineConfig.mvpDefault();
        GuideConfig guideConfig = GuideConfig.mvpDefault();
        EvalConfig evalConfig = EvalConfig.mvpDefault();
        // 通勤方式：MVP 主口径为公交，但高德 v5 公交接口（city1）实测报 MISSING_REQUIRED_PARAMS/20001
        //（任务 2.4 遗留，见测试报告），全链路联调改用驾车（v5 driving 无 citycode 依赖）跑通
        CommuteMode commuteMode = CommuteMode.DRIVING;

        ClusterDayArranger arranger = new ClusterDayArranger(
                structured, promptStore, commuteMatrixTool, weatherQueryTool, commuteMode);
        GuideMaterialCollector collector = new GuideMaterialCollector(
                webSearchTool, weatherQueryTool, guideConfig);
        SoftScoreJudge softScoreJudge = new SoftScoreJudge(structured, promptStore);
        PoiExistenceChecker existenceChecker = new PoiMapperExistenceChecker(poiMapper);

        // 自定义序列化器：注册 JavaTimeModule 使 LocalDate/LocalTime 可被 checkpoint 序列化
        AgentStateFactory<OverAllState> stateFactory = OverAllState::new;
        TripmapStateSerializer stateSerializer = new TripmapStateSerializer(stateFactory);

        try {
            CompiledGraph graph = new TripGraphAssembler(
                    new IntentCheckNode(structured, promptStore, intentConfig),
                    new BackgroundCollectNode(structured, promptStore, intentConfig),
                    new CandidateFilterNode(structured, promptStore, poiSearchTool),
                    new ClusterNode(spatialClusterTool),
                    new DayArrangeNode(arranger),
                    new DateArrangeNode(structured, promptStore),
                    new TimelineNode(arranger, commuteMatrixTool, timelineConfig),
                    new GuideNode(chatClient, promptStore, collector, guideConfig),
                    new EvalNode(softScoreJudge, existenceChecker, evalConfig),
                    stateSerializer)
                    .assemble();
            log.info("编排主图装配完成（9 节点 + 条件边路由 + interruptBefore(await_answer)）");
            return graph;
        } catch (GraphStateException e) {
            // 装配失败属开发期 bug（节点 id 不一致/边映射缺失），启动即失败
            throw new IllegalStateException("编排主图装配失败（图接线错误，属开发期 bug）", e);
        }
    }
}
