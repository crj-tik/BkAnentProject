package com.bkanent.common.rag;

import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ListingRegistrationOwnerVerifyContractTest {
    private static final String FACTS = "a".repeat(64), EVIDENCE = "b".repeat(64);

    private ListingRegistrationOwnerVerifyRequest selector(String rpc, String command, String facts, long owner,
                                                           String evidence) {
        return new ListingRegistrationOwnerVerifyRequest(2, rpc, command, facts, owner, evidence);
    }

    @Test
    void registrationBindsEveryFactAndUsesAnIndependentHashDomainWithoutInventedListingOrExecutionIds() {
        var original = selector("rpc-1", "register-1", FACTS, 9, EVIDENCE);
        String hash = RagCanonicalHash.requestHash(original);
        for (var altered : List.of(selector("rpc-2", "register-1", FACTS, 9, EVIDENCE),
                selector("rpc-1", "register-2", FACTS, 9, EVIDENCE),
                selector("rpc-1", "register-1", "c".repeat(64), 9, EVIDENCE),
                selector("rpc-1", "register-1", FACTS, 10, EVIDENCE),
                selector("rpc-1", "register-1", FACTS, 9, "d".repeat(64)))) {
            assertNotEquals(hash, RagCanonicalHash.requestHash(altered));
        }
        assertNotEquals(hash, RagCanonicalHash.requestHash(new ListingOwnerBindingVerifyRequest(2,
                "rpc-1", "register-1", 1, 0L, 9, EVIDENCE)));
        assertNotEquals(hash, RagCanonicalHash.requestHash(new ListingSubmissionOwnerVerifyRequest(2,
                ListingSubmissionOwnerVerifyRequest.PURPOSE, "rpc-1", "register-1", 1, 0L, 9, EVIDENCE)));
        assertEquals(List.of("contractVersion", "requestId", "registrationCommandId", "registrationFactsHash",
                        "ownerCustomerId", "authorizationEvidenceHash"), Arrays.stream(original.getClass()
                        .getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList());
    }

    @Test
    void invalidSelectorsFailClosedAndLegacyProviderCannotFallBackToExecutionProtocol() {
        assertThrows(RagException.class, () -> new ListingRegistrationOwnerVerifyRequest(1,
                "rpc-1", "register-1", FACTS, 9, EVIDENCE));
        assertThrows(RagException.class, () -> selector(" ", "register-1", FACTS, 9, EVIDENCE));
        assertThrows(RagException.class, () -> selector("rpc-1", "x".repeat(129), FACTS, 9, EVIDENCE));
        assertThrows(RagException.class, () -> selector("rpc-1", "register-1", "ABC", 9, EVIDENCE));
        assertThrows(RagException.class, () -> selector("rpc-1", "register-1", FACTS, 0, EVIDENCE));
        assertThrows(RagException.class, () -> selector("rpc-1", "register-1", FACTS, 9, null));
        CustomerProfileVerifyRpcService legacy = (request, envelope) -> fail("登记不能退回旧执行协议");
        assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                () -> legacy.verifyForListingRegistration(null, null, null)).code());
    }

    @Test
    void productionDubboCodecPreservesRegistrationCommandAndItsCanonicalHash() throws Exception {
        var original = selector("rpc-1", "register-1", FACTS, 9, EVIDENCE);
        var codec = new Fastjson2ConstructorSerialization();
        var bytes = new ByteArrayOutputStream();
        var out = codec.serialize(null, bytes);
        out.writeObject(original);
        out.flushBuffer();
        var transported = codec.deserialize(null, new ByteArrayInputStream(bytes.toByteArray()))
                .readObject(ListingRegistrationOwnerVerifyRequest.class);
        assertEquals(original, transported);
        assertEquals(RagCanonicalHash.requestHash(original), RagCanonicalHash.requestHash(transported));
    }
}
