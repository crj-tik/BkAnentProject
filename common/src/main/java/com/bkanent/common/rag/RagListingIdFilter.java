package com.bkanent.common.rag;

import java.util.List;

/** 只接受原请求已有的单一精确过滤，拒绝丢弃其他条件或改变召回策略。 */
public final class RagListingIdFilter {
    private RagListingIdFilter() { }

    public static long require(RagSearchRequest input) {
        if (input == null || input.filters().size() != 1) throw invalid();
        String value = input.filters().get(0).value().scalar();
        long id;
        try {
            id = Long.parseLong(value);
        } catch (NumberFormatException malformed) {
            throw invalid();
        }
        if (id <= 0) throw invalid();
        var only = new RagFilter("listingId", RagFilterOperator.EQ, RagValue.string(Long.toString(id)));
        var expected = new RagSearchRequest(1, input.requestId(), "listing.knowledge", input.query(),
                List.of(only), new RagRecallOptions(true, null, 100, 100), null, true, 200, 5,
                RagFailurePolicy.STRICT).normalized();
        if (!expected.equals(input)) throw invalid();
        return id;
    }

    private static RagException invalid() {
        return new RagException(RagErrorCode.INVALID_ARGUMENT, "listingFilter");
    }
}
