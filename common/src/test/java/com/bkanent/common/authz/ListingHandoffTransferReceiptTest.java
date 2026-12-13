package com.bkanent.common.authz;

import com.bkanent.common.listing.ListingCompletedTransferBasis;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ListingHandoffTransferReceiptTest {
    private static final Instant ISSUED = Instant.parse("2026-12-13T03:36:00Z");
    private static final long TIME = ISSUED.getEpochSecond();
    private static final String KEY_ID = "listing-proof-fixture";
    private static final String COMPLETION = "b43265cd-4a4f-42b8-ad80-cbebf02a2e75";
    private static final String DIGEST = "a".repeat(64);
    private static final String BASIS = ListingCompletedTransferBasis.of(11, 5, COMPLETION, 5678);
    private final UUID nonce = UUID.randomUUID(), assignment = UUID.randomUUID();

    @Test
    void verifiesOneExpectedListingProofBeforeTheLiveScopeCloses() throws Exception {
        var keys = keys();
        var subject = subject(nonce, 3, 4, 6, 9, 5, BASIS);
        var receipt = sign(subject, keys, TIME + 4);
        receipt.verify(subject, ISSUED.plusSeconds(4), Map.of(KEY_ID, keys.getPublic()), ISSUED.plusSeconds(3));
        assertRejected(AuthzErrorCode.EXPIRED, () -> receipt.verify(subject, ISSUED.plusSeconds(4),
                Map.of(KEY_ID, keys.getPublic()), ISSUED.plusSeconds(4)));
        assertRejected(AuthzErrorCode.EXPIRED, () -> receipt.verify(subject, ISSUED.plusSeconds(4),
                Map.of(KEY_ID, keys.getPublic()), ISSUED.minusMillis(1)));
        assertRejected(AuthzErrorCode.PERMISSION_DENIED, () -> receipt.verify(subject, ISSUED.plusSeconds(3),
                Map.of(KEY_ID, keys.getPublic()), ISSUED.plusSeconds(1)));
        assertRejected(AuthzErrorCode.INVALID_ARGUMENT, () -> sign(subject, keys, TIME + 6));
        assertRejected(AuthzErrorCode.INVALID_ARGUMENT, () -> new ListingHandoffTransferReceipt(subject, KEY_ID,
                Long.MAX_VALUE - 1, Long.MAX_VALUE, receipt.signature()));
        assertFalse(receipt.toString().contains(subject.draftId()));
    }

    @Test
    void cannotReuseTheSameSignedResultAcrossRequestAssignmentDutyArchiveRecipientOrTransfer() throws Exception {
        var keys = keys();
        var original = subject(nonce, 3, 4, 6, 9, 5, BASIS);
        var receipt = sign(original, keys, TIME + 4);
        for (var mismatched : new ListingHandoffTransferReceipt.Subject[]{
                subject(UUID.randomUUID(), 3, 4, 6, 9, 5, BASIS),
                subject(nonce, 2, 4, 6, 9, 5, BASIS),
                subject(nonce, 3, 3, 6, 9, 5, BASIS),
                subject(nonce, 3, 4, 7, 9, 5, BASIS),
                subject(nonce, 3, 4, 6, 10, 5, BASIS),
                subject(nonce, 3, 4, 6, 9, 6, BASIS),
                subject(nonce, 3, 4, 6, 9, 5, ListingCompletedTransferBasis.of(11, 5, COMPLETION, 5679))}) {
            assertRejected(AuthzErrorCode.PERMISSION_DENIED, () -> receipt.verify(mismatched, ISSUED.plusSeconds(4),
                    Map.of(KEY_ID, keys.getPublic()), ISSUED));
        }
        var wrongDraftVersion = new ListingHandoffTransferReceipt.Subject(original.requestNonce(), original.assignment(),
                original.assignmentVersion(), original.dutyVersion(), original.archiveVersion(), original.archiveDigest(),
                original.company(), original.department(), original.outgoing(), original.receiver(), original.draftId(),
                original.draftRevision() + 1, original.draftDigest(), original.decisionId(), original.accountId(),
                original.bindingVersion(), original.listingId(), original.listingVersion(), original.transferBasis());
        assertRejected(AuthzErrorCode.PERMISSION_DENIED, () -> receipt.verify(wrongDraftVersion, ISSUED.plusSeconds(4),
                Map.of(KEY_ID, keys.getPublic()), ISSUED));
        var alteredExpiry = new ListingHandoffTransferReceipt(original, KEY_ID, TIME, TIME + 5, receipt.signature());
        assertRejected(AuthzErrorCode.PERMISSION_DENIED, () -> alteredExpiry.verify(original, ISSUED.plusSeconds(5),
                Map.of(KEY_ID, keys.getPublic()), ISSUED));
        var foreign = keys();
        assertRejected(AuthzErrorCode.PERMISSION_DENIED, () -> receipt.verify(original, ISSUED.plusSeconds(4),
                Map.of(KEY_ID, foreign.getPublic()), ISSUED));
        assertRejected(AuthzErrorCode.PERMISSION_DENIED, () -> receipt.verify(original, ISSUED.plusSeconds(4), Map.of(), ISSUED));
    }

    @Test
    void groupApprovalKeepsItsExactDecisionIdentity() throws Exception {
        var keys = keys();
        var single = subject(nonce, 3, 4, 6, 9, 5, BASIS);
        var group = new ListingHandoffTransferReceipt.Subject(single.requestNonce(), single.assignment(),
                single.assignmentVersion(), single.dutyVersion(), single.archiveVersion(), single.archiveDigest(),
                single.company(), single.department(), single.outgoing(), single.receiver(), single.draftId(),
                single.draftRevision(), single.draftDigest(), "mgd-" + single.decisionId(), single.accountId(),
                single.bindingVersion(), single.listingId(), single.listingVersion(), single.transferBasis());
        var receipt = sign(group, keys, TIME + 4);
        var trusted = Map.of(KEY_ID, keys.getPublic());
        receipt.verify(group, ISSUED.plusSeconds(4), trusted, ISSUED);
        assertRejected(AuthzErrorCode.PERMISSION_DENIED, () -> receipt.verify(single, ISSUED.plusSeconds(4), trusted, ISSUED));
    }

    @Test
    void exactTransferBasisDoesNotMatchOtherListingVersionOrCompletion() {
        assertNotEquals(BASIS, ListingCompletedTransferBasis.of(12, 5, COMPLETION, 5678));
        assertNotEquals(BASIS, ListingCompletedTransferBasis.of(11, 6, COMPLETION, 5678));
        assertNotEquals(BASIS, ListingCompletedTransferBasis.of(11, 5, UUID.randomUUID().toString(), 5678));
        assertThrows(IllegalArgumentException.class, () -> ListingCompletedTransferBasis.of(11, 5, "draft-completion", 5678));
    }

    private ListingHandoffTransferReceipt.Subject subject(UUID request, long assignmentVersion, long dutyVersion,
            long archive, long receiver, long listingVersion, String basis) {
        return new ListingHandoffTransferReceipt.Subject(request, assignment, assignmentVersion, dutyVersion, archive,
                DIGEST, 4, 8, 7, receiver, "mtd-791fea26-f48d-4be6-8999-dd6f0d658672", 2, "b".repeat(64),
                "75a08752-82c6-4f07-a5f0-a0f8cb58613b", 21, 3, 11, listingVersion, basis);
    }

    private static KeyPair keys() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static ListingHandoffTransferReceipt sign(ListingHandoffTransferReceipt.Subject subject, KeyPair keys, long expires) {
        byte[] payload = ListingHandoffTransferReceipt.payload(subject, KEY_ID, TIME, expires);
        // 隔离测试签发，不创建产品签发器、用户令牌或权限。
        String signature = ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(
                ListingHandoffTransferReceipt.DOMAIN, "Ed25519", payload, keys.getPrivate()));
        return new ListingHandoffTransferReceipt(subject, KEY_ID, TIME, expires, signature);
    }

    private static void assertRejected(AuthzErrorCode expected, org.junit.jupiter.api.function.Executable operation) {
        assertEquals(expected, assertThrows(AuthzException.class, operation).code());
    }
}
