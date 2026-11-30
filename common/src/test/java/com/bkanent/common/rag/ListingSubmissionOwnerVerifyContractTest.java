package com.bkanent.common.rag;

import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.rpc.ListingSubmissionOwnerVerifyReceipt;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ListingSubmissionOwnerVerifyContractTest {
    private static final String EVIDENCE = "a".repeat(64);

    private ListingSubmissionOwnerVerifyRequest selector(String rpcId, String submission, long listing, long version,
                                                         long customer, String evidence) {
        return new ListingSubmissionOwnerVerifyRequest(2, ListingSubmissionOwnerVerifyRequest.PURPOSE, rpcId,
                submission, listing, version, customer, evidence);
    }

    @Test
    void v2GoldenHashBindsEachIndependentFieldIncludingRpcCorrelationAndStableSubmissionId() {
        var original = selector("id", "sub", 7, 0, 19, EVIDENCE);
        String hash = RagCanonicalHash.requestHash(original);
        assertEquals("580eca506eee39f13e58d0ac4c650324dcd654ab6fc00711defd817e673428fe", hash);
        for (var changed : List.of(selector("ids", "ub", 7, 0, 19, EVIDENCE),
                selector("id", "sub2", 7, 0, 19, EVIDENCE), selector("id", "sub", 8, 0, 19, EVIDENCE),
                selector("id", "sub", 7, 1, 19, EVIDENCE), selector("id", "sub", 7, 0, 18, EVIDENCE),
                selector("id", "sub", 7, 0, 19, "b".repeat(64)))) {
            assertNotEquals(hash, RagCanonicalHash.requestHash(changed));
        }
    }

    @Test
    void rejectsOtherVersionsPurposesAndIncompleteTargetsAndLeavesV1FunctionalInterfaceFailClosed() {
        assertThrows(RagException.class, () -> new ListingSubmissionOwnerVerifyRequest(1,
                ListingSubmissionOwnerVerifyRequest.PURPOSE, "id", "sub", 7, 0L, 19, EVIDENCE));
        assertThrows(RagException.class, () -> new ListingSubmissionOwnerVerifyRequest(2,
                "customer.read", "id", "sub", 7, 0L, 19, EVIDENCE));
        assertThrows(RagException.class, () -> new ListingSubmissionOwnerVerifyRequest(2,
                ListingSubmissionOwnerVerifyRequest.PURPOSE, "id", "sub", 7, null, 19, EVIDENCE));
        assertThrows(RagException.class, () -> selector("id", " ", 7, 0, 19, EVIDENCE));
        assertThrows(IllegalArgumentException.class, () -> new ListingSubmissionOwnerVerifyReceipt(1, "id", EVIDENCE,
                ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED, 9999));
        CustomerProfileVerifyRpcService legacyOnly = (request, authentication) -> fail("v2 cannot call v1");
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                () -> legacyOnly.verifyForListingSubmission(null, null, null)).code());
    }
}
