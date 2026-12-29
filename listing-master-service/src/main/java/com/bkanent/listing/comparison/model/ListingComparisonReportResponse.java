package com.bkanent.listing.comparison.model;

import com.bkanent.common.listing.ListingDataMode;
import com.bkanent.common.listing.ListingSourceSnapshot;

import java.time.Instant;
import java.util.List;

/** Immutable owner-scoped report bound to exact stable source revisions. */
public record ListingComparisonReportResponse(
        String reportId,
        String contractVersion,
        String rulesVersion,
        Instant createdAt,
        ListingDataMode dataMode,
        List<ListingSourceSnapshot> sources,
        List<ListingComparisonRow> rows,
        List<ListingComparisonMetric> metrics,
        String comparisonTableMarkdown,
        String conclusion,
        String pdfDownloadPath,
        List<ListingComparisonCard> cards,
        List<ListingComparisonMetricWinner> metricWinners,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        com.fasterxml.jackson.databind.JsonNode criteria,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        com.fasterxml.jackson.databind.JsonNode recommendationRef,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        com.bkanent.common.listing.ComparisonFreshness freshness,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String previousReportId) {
    public ListingComparisonReportResponse {
        sources = List.copyOf(sources);
        rows = List.copyOf(rows);
        metrics = List.copyOf(metrics);
        // 卡片投影在读取边界计算、从不存储；旧报告 JSON 缺这两个字段时反序列化为空。
        cards = cards == null ? List.of() : List.copyOf(cards);
        metricWinners = metricWinners == null ? List.of() : List.copyOf(metricWinners);
    }

    /** 保留原构造；旧磁盘报告不存在前版关联。 */
    public ListingComparisonReportResponse(String reportId,String contractVersion,String rulesVersion,Instant createdAt,
            ListingDataMode dataMode,List<ListingSourceSnapshot> sources,List<ListingComparisonRow> rows,
            List<ListingComparisonMetric> metrics,String comparisonTableMarkdown,String conclusion,String pdfDownloadPath,
            List<ListingComparisonCard> cards,List<ListingComparisonMetricWinner> metricWinners,
            com.fasterxml.jackson.databind.JsonNode criteria,com.fasterxml.jackson.databind.JsonNode recommendationRef,
            com.bkanent.common.listing.ComparisonFreshness freshness) {
        this(reportId,contractVersion,rulesVersion,createdAt,dataMode,sources,rows,metrics,comparisonTableMarkdown,
            conclusion,pdfDownloadPath,cards,metricWinners,criteria,recommendationRef,freshness,null);
    }

    /** 原存储 JSON 无 freshness，读取视图另行附带；原有生产/测试构造保持稳定。 */
    public ListingComparisonReportResponse(String reportId,String contractVersion,String rulesVersion,Instant createdAt,
            ListingDataMode dataMode,List<ListingSourceSnapshot> sources,List<ListingComparisonRow> rows,
            List<ListingComparisonMetric> metrics,String comparisonTableMarkdown,String conclusion,String pdfDownloadPath,
            List<ListingComparisonCard> cards,List<ListingComparisonMetricWinner> metricWinners,
            com.fasterxml.jackson.databind.JsonNode criteria,com.fasterxml.jackson.databind.JsonNode recommendationRef) {
        this(reportId,contractVersion,rulesVersion,createdAt,dataMode,sources,rows,metrics,comparisonTableMarkdown,
            conclusion,pdfDownloadPath,cards,metricWinners,criteria,recommendationRef,null);
    }

    public ListingComparisonReportResponse withFreshness(com.bkanent.common.listing.ComparisonFreshness value){
        return new ListingComparisonReportResponse(reportId,contractVersion,rulesVersion,createdAt,dataMode,sources,rows,metrics,
            comparisonTableMarkdown,conclusion,pdfDownloadPath,cards,metricWinners,criteria,recommendationRef,value,previousReportId);
    }

    /** 保持原通用报告及卡片投影的已发布构造，不要求迁移旧报告。 */
    public ListingComparisonReportResponse(String reportId,String contractVersion,String rulesVersion,Instant createdAt,
            ListingDataMode dataMode,List<ListingSourceSnapshot> sources,List<ListingComparisonRow> rows,
            List<ListingComparisonMetric> metrics,String comparisonTableMarkdown,String conclusion,String pdfDownloadPath,
            List<ListingComparisonCard> cards,List<ListingComparisonMetricWinner> metricWinners) {
        this(reportId,contractVersion,rulesVersion,createdAt,dataMode,sources,rows,metrics,comparisonTableMarkdown,
            conclusion,pdfDownloadPath,cards,metricWinners,null,null);
    }

    /** 兼容构造：无卡片投影的既有调用方（构建与存量反序列化）。 */
    public ListingComparisonReportResponse(
            String reportId, String contractVersion, String rulesVersion, Instant createdAt,
            ListingDataMode dataMode, List<ListingSourceSnapshot> sources,
            List<ListingComparisonRow> rows, List<ListingComparisonMetric> metrics,
            String comparisonTableMarkdown, String conclusion, String pdfDownloadPath) {
        this(reportId, contractVersion, rulesVersion, createdAt, dataMode, sources, rows, metrics,
                comparisonTableMarkdown, conclusion, pdfDownloadPath, null, null);
    }
}
