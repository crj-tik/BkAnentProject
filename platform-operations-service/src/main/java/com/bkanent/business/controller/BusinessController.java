package com.bkanent.business.controller;

import com.bkanent.business.model.BigDataDashboardResponse;
import com.bkanent.business.model.EmployeeDailyWorkloadResponse;
import com.bkanent.business.model.KpiAssessmentResponse;
import com.bkanent.business.model.ListingTurnoverReportResponse;
import com.bkanent.business.model.RankingItemResponse;
import com.bkanent.business.model.StoreDashboardResponse;
import com.bkanent.business.service.BusinessAnalyticsService;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.model.HealthStatusDTO;
import com.bkanent.common.model.KpiSummaryDTO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Business analytics controller.
 */
@RestController
@RequestMapping("/platform-operations/analytics")
public class BusinessController {

    private final BusinessAnalyticsService businessAnalyticsService;

    public BusinessController(BusinessAnalyticsService businessAnalyticsService) {
        this.businessAnalyticsService = businessAnalyticsService;
    }

    @GetMapping("/kpis/monthly")
    public ApiResponse<List<KpiSummaryDTO>> monthlyKpis(@RequestParam(name = "month") String month) {
        return history(businessAnalyticsService.listMonthlyKpis(month));
    }

    @GetMapping("/workloads/daily")
    public ApiResponse<List<EmployeeDailyWorkloadResponse>> dailyWorkloads(@RequestParam(name = "statDate") String statDate) {
        return history(businessAnalyticsService.listDailyWorkloads(statDate));
    }

    @GetMapping("/kpis/assessments")
    public ApiResponse<List<KpiAssessmentResponse>> assessments(@RequestParam(name = "month") String month) {
        return history(businessAnalyticsService.calculateKpiAssessments(month));
    }

    @GetMapping("/rankings")
    public ApiResponse<List<RankingItemResponse>> rankings(@RequestParam(name = "month") String month,
                                                           @RequestParam(name = "scope") String scope,
                                                           @RequestParam(name = "topN", defaultValue = "10") int topN) {
        return history(businessAnalyticsService.listRankings(month, scope, topN));
    }

    @PostMapping("/rankings/rebuild")
    public ApiResponse<Void> rebuildRankings(@RequestParam(name = "month") String month) {
        businessAnalyticsService.rebuildRanking(month);
        throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.GONE,"LEGACY_HISTORY_READ_ONLY");
    }

    @GetMapping("/listing-turnover-report")
    public ApiResponse<List<ListingTurnoverReportResponse>> turnoverReports(@RequestParam(name = "month") String month) {
        return history(businessAnalyticsService.listTurnoverReports(month));
    }

    @GetMapping("/store-dashboard")
    public ApiResponse<StoreDashboardResponse> storeDashboard(@RequestParam(name = "storeName") String storeName) {
        return history(businessAnalyticsService.getStoreDashboard(storeName));
    }

    @GetMapping("/big-dashboard")
    public ApiResponse<BigDataDashboardResponse> bigDashboard(@RequestParam(name = "month") String month,
                                                              @RequestParam(name = "startDate") String startDate,
                                                              @RequestParam(name = "endDate") String endDate,
                                                              @RequestParam(name = "regionName", required = false) String regionName,
                                                              @RequestParam(name = "topN", defaultValue = "5") int topN) {
        return history(businessAnalyticsService.getBigDataDashboard(month, startDate, endDate, regionName, topN));
    }

    // 即使旧资料为空，响应也必须明确来源；不得被展示为新版0套/0元。
    private static <T> ApiResponse<T> history(T data){
        return new ApiResponse<>(true,"0","LEGACY_HISTORY_ONLY",data);
    }

    @GetMapping("/health")
    public ApiResponse<HealthStatusDTO> health() {
        return ApiResponse.ok(new HealthStatusDTO("platform-operations-service", "UP", "1.0.0-SNAPSHOT"));
    }
}
