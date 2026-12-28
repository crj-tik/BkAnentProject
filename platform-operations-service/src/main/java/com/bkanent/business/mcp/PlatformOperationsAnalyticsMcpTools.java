package com.bkanent.business.mcp;

import com.bkanent.business.service.BusinessAnalyticsService;
import com.bkanent.common.model.KpiSummaryDTO;
import com.bkanent.common.tool.McpTool;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class PlatformOperationsAnalyticsMcpTools implements McpTool {

    private final BusinessAnalyticsService businessAnalyticsService;

    public PlatformOperationsAnalyticsMcpTools(BusinessAnalyticsService businessAnalyticsService) {
        this.businessAnalyticsService = businessAnalyticsService;
    }

    @Tool(description = "仅查指定月份旧口径历史KPI（LEGACY_HISTORY_ONLY），不可用于新版签约、完成、佣金或正式排名；缺记录为未知。")
    public List<KpiSummaryDTO> queryMonthlyKpis(
            @ToolParam(description = "月份，格式 yyyy-MM，例如 2026-01") String month) {
        return businessAnalyticsService.listMonthlyKpis(month);
    }
}
