package com.bkanent.common.listing;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.Serializable;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation;

/** 当前已核历史使用权后的独立来源观察元数据；只在读取视图生成，不写入报告事实。 */
public record ComparisonFreshness(HistoryObservation state,String checkedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String notice) implements Serializable {
    public static final String CHANGED_NOTICE="部分房源信息已变化，此报告为历史版本。";
    public static final String UNVERIFIED_NOTICE="当前房源信息暂无法核对，此报告为历史版本。";

    public ComparisonFreshness {
        Objects.requireNonNull(state);
        if(checkedAt==null||!Instant.parse(checkedAt).toString().equals(checkedAt))throw new IllegalArgumentException("INVALID_COMPARISON_CHECK_TIME");
        if(!Objects.equals(notice,noticeFor(state)))throw new IllegalArgumentException("INVALID_COMPARISON_FRESHNESS_NOTICE");
    }

    public static ComparisonFreshness at(HistoryObservation state,String checkedAt){
        return new ComparisonFreshness(state,checkedAt,noticeFor(state));
    }

    public static ComparisonFreshness now(HistoryObservation state){
        return at(state,Instant.now().toString());
    }

    private static String noticeFor(HistoryObservation state){
        return switch(state){case CURRENT->null;case CHANGED->CHANGED_NOTICE;case UNVERIFIED->UNVERIFIED_NOTICE;};
    }

    /** 统一现行 ReportView Schema，CURRENT 不包含提醒键。 */
    public Map<String,Object> wire(){
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("state",state.name());result.put("checkedAt",checkedAt);
        if(notice!=null)result.put("notice",notice);
        return Map.copyOf(result);
    }
}
