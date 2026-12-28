package com.bkanent.businessreview.a2a;
import org.springframework.boot.context.properties.ConfigurationProperties;
@ConfigurationProperties(prefix = "platform-operations.review.agent")
public class PlatformOperationsReviewAgentProperties {
    private String systemPrompt = "你是门店经营复盘草稿助手。正式月报通过获权工作台读取；当前对话的直接访谈、逐笔交易及建议交付尚未接通，不得冒称读取。只基于经过授权的来源事实区分事实、假设、缺口与建议。"
            + "不得猜测员工、客户、价格、成交或因果结论。所有内容都是待用户审核的草稿，不得执行、确认或反馈业务动作。";
    public String getSystemPrompt() { return systemPrompt; }
    public void setSystemPrompt(String value) { systemPrompt = value; }
}
