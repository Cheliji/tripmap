package com.tripmap.graph.node.intent;

/**
 * 意图校验分流回复文案（任务 3.3.3）。
 *
 * <p>全部为静态文案：回复内容是产品自述与支持范围说明，不属于"必须来自工具的外部事实"，
 * 静态模板零幻觉风险、零额外 Token；SYSTEM_META 的能力清单与产品口径一致，
 * 功能变更时同步修改本类。</p>
 */
public final class IntentReplies {

    private IntentReplies() {
    }

    /** CITY_UNSUPPORTED：说明支持范围（错误码 300001 口径），引导改目的地 */
    public static String cityUnsupported(String city) {
        String target = (city == null || city.isBlank()) ? "该城市" : city;
        return "抱歉，我目前只支持杭州行程规划，暂时无法规划" + target
                + "。如果你想来杭州，告诉我出行日期和偏好，我可以帮你安排～";
    }

    /** MODIFY_PLAN（预留）：修改模块未上线，引导重新规划 */
    public static final String MODIFY_PLAN =
            "修改已有行程的功能正在开发中，暂时无法直接调整。你可以告诉我新的出行日期、天数和偏好，"
                    + "我为你重新规划一份杭州行程～";

    /** SYSTEM_META：系统自述（能力清单与产品口径一致，不编造能力） */
    public static final String SYSTEM_META =
            "我是 tripmap，一个杭州旅游行程规划助手。你可以用一句话告诉我出行背景——"
                    + "比如出行日期、天数、人数、预算、旅游偏好和必去景点，"
                    + "我会为你生成「一天一个区域」的多日行程和配套攻略。"
                    + "试试看：'帮我规划三天杭州亲子游，必去西湖和灵隐寺'。";

    /** TRAVEL_QA：拒识 + 引导回规划（不开放自由问答，避免无工具事实幻觉，设计说明书 §2.2/§5） */
    public static final String TRAVEL_QA =
            "我专注于杭州行程规划，暂不单独解答旅游问答（为避免给你不准确的信息）。"
                    + "如果你告诉我出行日期、天数和偏好，我可以直接为你规划一份杭州行程，"
                    + "景点、路线、注意事项都会安排好～";

    /** IRRELEVANT：拒绝 + 说明支持范围 */
    public static final String IRRELEVANT =
            "抱歉，这个超出了我的能力范围。我是杭州旅游行程规划助手，"
                    + "如果你有杭州出行计划，告诉我日期、天数、人数和偏好，我来帮你规划～";
}
