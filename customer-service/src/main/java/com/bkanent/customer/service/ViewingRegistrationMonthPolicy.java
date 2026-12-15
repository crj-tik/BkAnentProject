package com.bkanent.customer.service;

import org.springframework.stereotype.Component;

import java.io.Serial;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.stream.Stream;

@Component
public class ViewingRegistrationMonthPolicy {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    public void requireOrdinaryMonth(Stream<Instant> occurredAt, Instant recordedAt) {
        var month = YearMonth.from(recordedAt.atZone(BUSINESS_ZONE));
        // 旧月普通入口不能生成业绩候选；审批封存须走独立可信流程，不能借普通登记或异常备注代替。
        if (occurredAt.anyMatch(at -> !month.equals(YearMonth.from(at.atZone(BUSINESS_ZONE))))) {
            throw new HistoryReviewRequired();
        }
    }

    public static final class HistoryReviewRequired extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
        public static final String CODE = "HISTORICAL_VIEWING_REVIEW_REQUIRED";
    }
}
