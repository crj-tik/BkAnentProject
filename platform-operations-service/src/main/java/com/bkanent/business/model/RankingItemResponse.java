package com.bkanent.business.model;

import java.math.BigDecimal;

/**
 * 排行榜项响应。
 */
public record RankingItemResponse(
        /** 业务属性：rankNo。 */
        Integer rankNo,
        /** 业务属性：rankingScope。 */
        String rankingScope,
        /** 业务属性：subjectName。 */
        String subjectName,
        /** 业务属性：scoreValue。 */
        BigDecimal scoreValue
) {
    /** 旧经营口径资料，不是新版实时成交或已确认佣金。 */
    @com.fasterxml.jackson.annotation.JsonProperty("dataMode")
    public String dataMode(){return "LEGACY_HISTORY_ONLY";}
}
