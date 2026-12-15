package com.bkanent.customer.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ViewingRegistrationMonthPolicyTest {
    private final ViewingRegistrationMonthPolicy policy = new ViewingRegistrationMonthPolicy();

    @Test
    void matchesBeijingNaturalMonthAndRejectsWholeMixedTrip() {
        var last = Instant.parse("2026-11-30T15:59:59.999Z");
        var first = last.plusMillis(1);
        var midday = first.plusSeconds(43_200);
        assertDoesNotThrow(() -> policy.requireOrdinaryMonth(Stream.of(last), last));
        assertDoesNotThrow(() -> policy.requireOrdinaryMonth(Stream.of(first, midday), midday));
        assertThrows(ViewingRegistrationMonthPolicy.HistoryReviewRequired.class,
                () -> policy.requireOrdinaryMonth(Stream.of(last), first));
        assertThrows(ViewingRegistrationMonthPolicy.HistoryReviewRequired.class,
                () -> policy.requireOrdinaryMonth(Stream.of(first, last), midday));
    }
}
