package com.bkanent.business.model;

import java.math.BigDecimal;

/**
 * 大数据看板门店聚合响应。
 */
public record DashboardStoreAggregateResponse(
        /** 业务属性：storeName。 */
        String storeName,
        /** 业务属性：regionName。 */
        String regionName,
        /** 业务属性：activeListingCount。 */
        Integer activeListingCount,
        /** 业务属性：viewingCount。 */
        Integer viewingCount,
        /** 业务属性：newCustomerCount。 */
        Integer newCustomerCount,
        /** 业务属性：dealCount。 */
        Integer dealCount,
        /** 业务属性：performanceAmount。 */
        BigDecimal performanceAmount,
        /** 业务属性：satisfactionScore。 */
        BigDecimal satisfactionScore
) {
    /** 旧经营口径资料，不是新版实时成交或已确认佣金。 */
    @com.fasterxml.jackson.annotation.JsonProperty("dataMode")
    public String dataMode(){return "LEGACY_HISTORY_ONLY";}
}
