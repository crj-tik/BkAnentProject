package com.bkanent.business.service.impl;

import com.bkanent.business.config.AnalyticsRankingProperties;
import com.bkanent.business.config.AnalyticsRedisProperties;
import com.bkanent.business.converter.BusinessConverter;
import com.bkanent.business.entity.EmployeeKpiStatEntity;
import com.bkanent.business.entity.StoreDashboardSnapshotEntity;
import com.bkanent.business.enums.RankingScopeEnum;
import com.bkanent.business.model.BigDataDashboardResponse;
import com.bkanent.business.model.DashboardRegionAggregateResponse;
import com.bkanent.business.model.DashboardStoreAggregateResponse;
import com.bkanent.business.model.EmployeeDailyWorkloadResponse;
import com.bkanent.business.model.KpiAssessmentResponse;
import com.bkanent.business.model.ListingTurnoverReportResponse;
import com.bkanent.business.model.RankingItemResponse;
import com.bkanent.business.model.StoreDashboardResponse;
import com.bkanent.business.service.BusinessAnalyticsService;
import com.bkanent.business.service.EmployeeDailyWorkloadService;
import com.bkanent.business.service.KpiStatService;
import com.bkanent.business.service.ListingTurnoverStatService;
import com.bkanent.business.service.StoreDashboardSnapshotService;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.model.KpiSummaryDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 职能业务分析服务实现。
 */
@Service
public class BusinessAnalyticsServiceImpl implements BusinessAnalyticsService {

    private static final Logger log = LoggerFactory.getLogger(BusinessAnalyticsServiceImpl.class);

    private final KpiStatService kpiStatService;
    private final EmployeeDailyWorkloadService employeeDailyWorkloadService;
    private final ListingTurnoverStatService listingTurnoverStatService;
    private final StoreDashboardSnapshotService storeDashboardSnapshotService;
    private final BusinessConverter businessConverter;
    private final AnalyticsRankingProperties businessRankingProperties;
    private final AnalyticsRedisProperties businessRedisProperties;
    private final Optional<StringRedisTemplate> stringRedisTemplate;

    public BusinessAnalyticsServiceImpl(KpiStatService kpiStatService,
                                        EmployeeDailyWorkloadService employeeDailyWorkloadService,
                                        ListingTurnoverStatService listingTurnoverStatService,
                                        StoreDashboardSnapshotService storeDashboardSnapshotService,
                                        BusinessConverter businessConverter,
                                        AnalyticsRankingProperties businessRankingProperties,
                                        AnalyticsRedisProperties businessRedisProperties,
                                        Optional<StringRedisTemplate> stringRedisTemplate) {
        this.kpiStatService = kpiStatService;
        this.employeeDailyWorkloadService = employeeDailyWorkloadService;
        this.listingTurnoverStatService = listingTurnoverStatService;
        this.storeDashboardSnapshotService = storeDashboardSnapshotService;
        this.businessConverter = businessConverter;
        this.businessRankingProperties = businessRankingProperties;
        this.businessRedisProperties = businessRedisProperties;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public List<KpiSummaryDTO> listMonthlyKpis(String month) {
        VerifiedDomainAuthorization.requireOperation("business.kpi.read.all");
        return kpiStatService.listByMonth(month).stream()
                .map(businessConverter::toKpiSummary)
                .toList();
    }

    @Override
    public List<EmployeeDailyWorkloadResponse> listDailyWorkloads(String statDate) {
        VerifiedDomainAuthorization.requireOperation("business.workload.read.all");
        return employeeDailyWorkloadService.listByDate(statDate).stream()
                .map(businessConverter::toDailyWorkload)
                .toList();
    }

    @Override
    public List<KpiAssessmentResponse> calculateKpiAssessments(String month) {
        VerifiedDomainAuthorization.requireOperation("business.assessment.calculate.all");
        return kpiStatService.listByMonth(month).stream()
                .map(this::normalizeAssessment)
                .map(businessConverter::toAssessment)
                .toList();
    }

    @Override
    public List<RankingItemResponse> listRankings(String month, String scope, int topN) {
        VerifiedDomainAuthorization.requireOperation("business.ranking.read.all");
        if (!RankingScopeEnum.contains(scope)) {
            throw new IllegalArgumentException("排行榜范围不合法: " + scope);
        }
        List<RankingItemResponse> redisRanking = listRankingsFromRedis(month, scope, topN);
        if (!redisRanking.isEmpty()) {
            return redisRanking;
        }
        return listRankingsFromMysql(month, scope, topN);
    }

    @Override
    public List<ListingTurnoverReportResponse> listTurnoverReports(String month) {
        VerifiedDomainAuthorization.requireOperation("business.turnover.read.all");
        return listingTurnoverStatService.listByMonth(month).stream()
                .map(businessConverter::toTurnoverReport)
                .toList();
    }

    @Override
    public StoreDashboardResponse getStoreDashboard(String storeName) {
        VerifiedDomainAuthorization.requireOperation("business.store-dashboard.read.all");
        return businessConverter.toDashboard(storeDashboardSnapshotService.getLatestByStoreName(storeName));
    }

    @Override
    public BigDataDashboardResponse getBigDataDashboard(String month,
                                                        String startDate,
                                                        String endDate,
                                                        String regionName,
                                                        int topN) {
        VerifiedDomainAuthorization.requireOperation("business.dashboard.read.all");
        VerifiedDomainAuthorization.requirePermission("business.store-dashboard.read.all");
        VerifiedDomainAuthorization.requirePermission("business.ranking.read.all");
        VerifiedDomainAuthorization.requirePermission("business.turnover.read.all");
        List<StoreDashboardSnapshotEntity> snapshots = storeDashboardSnapshotService.listByDateRange(startDate, endDate, regionName);
        List<DashboardStoreAggregateResponse> storeAggregates = buildStoreAggregates(snapshots, topN);
        List<DashboardRegionAggregateResponse> regionAggregates = buildRegionAggregates(snapshots);
        List<RankingItemResponse> topBrokers = listRankings(month, RankingScopeEnum.PERSONAL.name(), topN);
        List<ListingTurnoverReportResponse> turnoverHighlights = listTurnoverReports(month).stream()
                .filter(report -> !StringUtils.hasText(regionName) || regionName.equals(report.regionName()))
                .limit(topN)
                .toList();
        return new BigDataDashboardResponse(
                month,
                startDate,
                endDate,
                regionName,
                storeAggregates.size(),
                sumCounts(storeAggregates.stream().map(DashboardStoreAggregateResponse::activeListingCount).toList()),
                sumCounts(storeAggregates.stream().map(DashboardStoreAggregateResponse::viewingCount).toList()),
                sumCounts(storeAggregates.stream().map(DashboardStoreAggregateResponse::newCustomerCount).toList()),
                sumCounts(storeAggregates.stream().map(DashboardStoreAggregateResponse::dealCount).toList()),
                sumMoney(storeAggregates.stream().map(DashboardStoreAggregateResponse::performanceAmount).toList()),
                calculateAverageSatisfaction(snapshots),
                calculateAverageTurnoverDays(turnoverHighlights),
                storeAggregates,
                regionAggregates,
                topBrokers,
                turnoverHighlights
        );
    }

    @Override
    public void rebuildRanking(String month) {
        VerifiedDomainAuthorization.requireOperation("business.ranking.rebuild.all");
        // 历史排行仅保留原有资料，不再删除、写入或重建旧 Redis 榜单。
        throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.GONE,"LEGACY_HISTORY_READ_ONLY");
    }

    private EmployeeKpiStatEntity normalizeAssessment(EmployeeKpiStatEntity entity) {
        if (entity.getClosedDeals() != null && entity.getViewingCount() != null && entity.getViewingCount() > 0) {
            entity.setConversionRate(BigDecimal.valueOf(entity.getClosedDeals())
                    .divide(BigDecimal.valueOf(entity.getViewingCount()), 4, RoundingMode.HALF_UP));
        }
        // 缺历史来源保持未知，不将缺值改写为零。
        return entity;
    }

    private List<RankingItemResponse> listRankingsFromRedis(String month, String scope, int topN) {
        if (!businessRankingProperties.isUseRedis() || !businessRedisProperties.isEnabled() || stringRedisTemplate.isEmpty()) {
            return List.of();
        }
        try {
            String key = buildRankingKey(month, scope);
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> typedTuples =
                    stringRedisTemplate.get().opsForZSet().reverseRangeWithScores(key, 0, topN - 1);

            if (typedTuples == null) {
                return List.of();
            }
            int rank = 1;
            List<RankingItemResponse> responses = new ArrayList<>();
            for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> tuple : typedTuples) {
                responses.add(new RankingItemResponse(rank++, scope.toUpperCase(), tuple.getValue(),
                        tuple.getScore()==null?null:BigDecimal.valueOf(tuple.getScore())));
            }
            return responses;
        } catch (Exception exception) {
            log.warn("读取 Redis 排行榜失败，降级使用 MySQL，原因={}", exception.getMessage());
            return List.of();
        }
    }

    private List<RankingItemResponse> listRankingsFromMysql(String month, String scope, int topN) {
        List<EmployeeKpiStatEntity> entities = kpiStatService.listByMonth(month).stream()
                .map(this::normalizeAssessment)
                .toList();
        if (RankingScopeEnum.PERSONAL.name().equalsIgnoreCase(scope)) {
            return buildPersonalRanking(entities, topN);
        }
        if (RankingScopeEnum.STORE.name().equalsIgnoreCase(scope)) {
            return buildGroupRanking(entities, scope, topN, EmployeeKpiStatEntity::getStoreName);
        }
        return buildGroupRanking(entities, scope, topN, EmployeeKpiStatEntity::getRegionName);
    }

    private List<RankingItemResponse> buildPersonalRanking(List<EmployeeKpiStatEntity> entities, int topN) {
        List<EmployeeKpiStatEntity> sortedEntities = entities.stream()
                .filter(entity->entity.getPerformanceAmount()!=null)
                .sorted(Comparator.comparing(EmployeeKpiStatEntity::getPerformanceAmount).reversed()
                        .thenComparing(EmployeeKpiStatEntity::getCompletionRate, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        List<RankingItemResponse> responses = new ArrayList<>();
        for (int index = 0; index < sortedEntities.size() && index < topN; index++) {
            EmployeeKpiStatEntity entity = sortedEntities.get(index);
            responses.add(new RankingItemResponse(index + 1, RankingScopeEnum.PERSONAL.name(),
                    entity.getEmployeeName(), entity.getPerformanceAmount()));
        }
        return responses;
    }

    private List<RankingItemResponse> buildGroupRanking(List<EmployeeKpiStatEntity> entities,
                                                        String scope,
                                                        int topN,
                                                        java.util.function.Function<EmployeeKpiStatEntity, String> groupFunction) {
        Map<String,BigDecimal> scoreMap=new java.util.HashMap<>();
        entities.stream().filter(entity->StringUtils.hasText(groupFunction.apply(entity)))
                .collect(Collectors.groupingBy(groupFunction)).forEach((name,group)->{
                    var score=sumMoney(group.stream().map(EmployeeKpiStatEntity::getPerformanceAmount).toList());
                    if(score!=null)scoreMap.put(name,score);
                });
        List<Map.Entry<String, BigDecimal>> entries = scoreMap.entrySet().stream()
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
                .limit(topN)
                .toList();
        List<RankingItemResponse> responses = new ArrayList<>();
        for (int index = 0; index < entries.size(); index++) {
            Map.Entry<String, BigDecimal> entry = entries.get(index);
            responses.add(new RankingItemResponse(index + 1, scope.toUpperCase(), entry.getKey(), entry.getValue()));
        }
        return responses;
    }

    private String buildRankingKey(String month, String scope) {
        return businessRedisProperties.getRankingKeyPrefix() + month + ":" + scope.toUpperCase();
    }

    private List<DashboardStoreAggregateResponse> buildStoreAggregates(List<StoreDashboardSnapshotEntity> snapshots, int topN) {
        Map<String, List<StoreDashboardSnapshotEntity>> groupedStoreMap = snapshots.stream()
                .collect(Collectors.groupingBy(entity -> entity.getStoreName() + "@" + entity.getRegionName(),
                        LinkedHashMap::new, Collectors.toList()));
        return groupedStoreMap.values().stream()
                .map(this::toStoreAggregate)
                .sorted(Comparator.comparing(DashboardStoreAggregateResponse::performanceAmount,Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(DashboardStoreAggregateResponse::dealCount,Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(topN)
                .toList();
    }

    private DashboardStoreAggregateResponse toStoreAggregate(List<StoreDashboardSnapshotEntity> snapshots) {
        StoreDashboardSnapshotEntity latestSnapshot = snapshots.stream()
                .max(Comparator.comparing(StoreDashboardSnapshotEntity::getStatDate)
                        .thenComparing(StoreDashboardSnapshotEntity::getId))
                .orElse(null);
        String storeName = latestSnapshot == null ? null : latestSnapshot.getStoreName();
        String regionName = latestSnapshot == null ? null : latestSnapshot.getRegionName();
        Integer activeListingCount = latestSnapshot == null ? null : latestSnapshot.getActiveListingCount();
        Integer viewingCount = sumCounts(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayViewingCount).toList());
        Integer newCustomerCount = sumCounts(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayNewCustomerCount).toList());
        Integer dealCount = sumCounts(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayDealCount).toList());
        BigDecimal performanceAmount = sumMoney(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayPerformanceAmount).toList());
        BigDecimal satisfactionScore=calculateAverageSatisfaction(snapshots);
        return new DashboardStoreAggregateResponse(
                storeName,
                regionName,
                activeListingCount,
                viewingCount,
                newCustomerCount,
                dealCount,
                performanceAmount,
                satisfactionScore
        );
    }

    private List<DashboardRegionAggregateResponse> buildRegionAggregates(List<StoreDashboardSnapshotEntity> snapshots) {
        return snapshots.stream()
                .filter(snapshot -> StringUtils.hasText(snapshot.getRegionName()))
                .collect(Collectors.groupingBy(StoreDashboardSnapshotEntity::getRegionName, LinkedHashMap::new, Collectors.toList()))
                .entrySet().stream()
                .map(entry -> toRegionAggregate(entry.getKey(), entry.getValue()))
                .sorted(Comparator.comparing(DashboardRegionAggregateResponse::performanceAmount,Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(DashboardRegionAggregateResponse::dealCount,Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    private DashboardRegionAggregateResponse toRegionAggregate(String regionName, List<StoreDashboardSnapshotEntity> snapshots) {
        int storeCount = (int) snapshots.stream()
                .map(StoreDashboardSnapshotEntity::getStoreName)
                .filter(StringUtils::hasText)
                .distinct()
                .count();
        Integer activeListingCount = sumCounts(snapshots.stream()
                .collect(Collectors.toMap(StoreDashboardSnapshotEntity::getStoreName, entity -> entity,
                        (left, right) -> left.getStatDate().compareTo(right.getStatDate()) >= 0 ? left : right))
                .values().stream().map(StoreDashboardSnapshotEntity::getActiveListingCount).toList());
        Integer viewingCount = sumCounts(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayViewingCount).toList());
        Integer newCustomerCount = sumCounts(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayNewCustomerCount).toList());
        Integer dealCount = sumCounts(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayDealCount).toList());
        BigDecimal performanceAmount = sumMoney(snapshots.stream().map(StoreDashboardSnapshotEntity::getTodayPerformanceAmount).toList());
        return new DashboardRegionAggregateResponse(
                regionName,
                storeCount,
                activeListingCount,
                viewingCount,
                newCustomerCount,
                dealCount,
                performanceAmount,
                calculateAverageSatisfaction(snapshots)
        );
    }

    private static Integer sumCounts(List<Integer> values){
        return values.isEmpty()||values.contains(null)?null:values.stream().reduce(0,Integer::sum);
    }
    private static BigDecimal sumMoney(List<BigDecimal> values){
        return values.isEmpty()||values.contains(null)?null:values.stream().reduce(BigDecimal.ZERO,BigDecimal::add);
    }
    private BigDecimal calculateAverageSatisfaction(List<StoreDashboardSnapshotEntity> snapshots) {
        var scores=snapshots.stream().map(StoreDashboardSnapshotEntity::getSatisfactionScore).toList();
        var total=sumMoney(scores);
        return total==null?null:total.divide(BigDecimal.valueOf(scores.size()),2,RoundingMode.HALF_UP);
    }
    private BigDecimal calculateAverageTurnoverDays(List<ListingTurnoverReportResponse> reports) {
        var days=reports.stream().map(ListingTurnoverReportResponse::totalTurnoverDays).toList();
        var total=sumCounts(days);
        return total==null?null:BigDecimal.valueOf(total).divide(BigDecimal.valueOf(days.size()),2,RoundingMode.HALF_UP);
    }
}
