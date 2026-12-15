package com.bkanent.common.a2a.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MarketingRecoveryInventoryProofTest {
    @Test
    void inflightScopeAndChallengeCannotBeReusedByOldEvidences() throws Exception {
        var now=Instant.parse("2026-12-15T10:30:00Z");
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var market=keys.generateKeyPair();
        var agent=keys.generateKeyPair();
        var scope=new MarketingRecoveryInventoryProof.Scope(11,8,41,42,97,new UUID(11,41),1,2,3,"a".repeat(64));
        var r=new MarketingRecoveryInventoryProof.Request(scope,UUID.randomUUID(),now.getEpochSecond(),now.plusSeconds(5).getEpochSecond());
        var req=MarketingRecoveryInventoryProof.inFlightRequest(r,"m",market.getPrivate());
        assertEquals(r,MarketingRecoveryInventoryProof.verifyInFlightRequest(req,"m",market.getPublic(),now));
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyRequest(req,"m",market.getPublic(),now));
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyReviewInventoryRequest(req,"m",market.getPublic(),now));
        var origin=new MarketingSaveLineage.Origin("41",11,8,"private-run","private-original","private-root");
        var save=new MarketingSaveLineage.AgentCommand(origin,"exact-resume",null);
        var row=MarketingRecoveryInventoryProof.inFlightItem(r,save,null,"b".repeat(64),agent.getPrivate());
        var decision=new MarketingReturnLineage.Pending(origin,"exact-return","original-wait","approval","d".repeat(64),
                "mwd-01234567-0123-0123-0123-0123456789ab",7,"c".repeat(64));
        var sameDraftDifferentWork=MarketingRecoveryInventoryProof.inFlightItem(r,null,decision,"b".repeat(64),agent.getPrivate());
        org.junit.jupiter.api.Assertions.assertNotEquals(row.opaqueRef(),sameDraftDifferentWork.opaqueRef());
        var result=MarketingRecoveryInventoryProof.inFlightResponse(req,MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS,
                List.of(row),now,"a",agent.getPrivate());
        assertEquals(List.of(row),MarketingRecoveryInventoryProof.verifyInFlightResponse(req,result,"a",agent.getPublic(),now).items());
        org.junit.jupiter.api.Assertions.assertFalse(result.toString().contains("private-original"));
        var next=new MarketingRecoveryInventoryProof.Request(scope,UUID.randomUUID(),r.issuedAt(),r.expiresAt());
        org.junit.jupiter.api.Assertions.assertNotEquals(row.challengeJoin(),MarketingRecoveryInventoryProof.inFlightJoin(next,save,null));
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyInFlightResponse(
                MarketingRecoveryInventoryProof.inFlightRequest(next,"m",market.getPrivate()),result,"a",agent.getPublic(),now));
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyInFlightResponse(
                req,result,"a",agent.getPublic(),now.plusSeconds(5))).code());
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.inFlightResponse(req,
                MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS,List.of(row,row),now,"a",agent.getPrivate()));
    }

    @Test
    void liveReviewProofIsPurposeNonceVersionAndFreshnessBound() throws Exception {
        var now=Instant.parse("2026-12-15T10:30:00Z");
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var market=keys.generateKeyPair();
        var agent=keys.generateKeyPair();
        var scope=new MarketingRecoveryInventoryProof.Scope(11,8,41,42,97,new UUID(11,41),1,2,3,"a".repeat(64));
        var r=new MarketingRecoveryInventoryProof.Request(scope,UUID.randomUUID(),now.getEpochSecond(),now.plusSeconds(5).getEpochSecond());
        var req=MarketingRecoveryInventoryProof.reviewInventoryRequest(r,"m",market.getPrivate());
        assertEquals(r,MarketingRecoveryInventoryProof.verifyReviewInventoryRequest(req,"m",market.getPublic(),now));
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyBlockerRequest(req,"m",market.getPublic(),now));
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyRequest(req,"m",market.getPublic(),now));
        var row=MarketingRecoveryInventoryProof.reviewItem(scope,"private-run","private-command","private-approval","mwd-hidden",3,"b".repeat(64),agent.getPrivate());
        var drift=MarketingRecoveryInventoryProof.reviewItem(scope,"private-run","private-command","private-approval","mwd-hidden",4,"b".repeat(64),agent.getPrivate());
        assertEquals(row.opaqueRef(),drift.opaqueRef());
        org.junit.jupiter.api.Assertions.assertNotEquals(row.versionDigest(),drift.versionDigest());
        var exact=MarketingRecoveryInventoryProof.reviewInventoryResponse(req,MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS,
                List.of(row),now,"a",agent.getPrivate());
        assertEquals(List.of(row),MarketingRecoveryInventoryProof.verifyReviewInventoryResponse(req,exact,"a",agent.getPublic(),now).items());
        var another=MarketingRecoveryInventoryProof.reviewInventoryRequest(new MarketingRecoveryInventoryProof.Request(scope,
                UUID.randomUUID(),r.issuedAt(),r.expiresAt()),"m",market.getPrivate());
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyReviewInventoryResponse(another,exact,"a",agent.getPublic(),now));
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->
                MarketingRecoveryInventoryProof.verifyReviewInventoryResponse(req,exact,"a",agent.getPublic(),now.plusSeconds(5))).code());
        var forged=new MarketingRecoveryInventoryProof.ReviewInventoryProof(exact.requestHash(),exact.observedAt(),
                MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY,List.of(),exact.keyId(),exact.signature());
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.verifyReviewInventoryResponse(req,forged,"a",agent.getPublic(),now));
        assertThrows(AuthzException.class,()->MarketingRecoveryInventoryProof.reviewInventoryResponse(req,
                MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS,List.of(row,row),now,"a",agent.getPrivate()));
    }

    @Test
    void signedInventoryIsBoundToOriginalDepartmentVersionAndNonce() throws Exception {
        var now = Instant.parse("2026-12-12T10:30:00Z");
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var market = generator.generateKeyPair();
        var agent = generator.generateKeyPair();
        var scoped = new MarketingRecoveryInventoryProof.Scope(11, 8, 41, 42, 99,
                new UUID(11, 41), 3, 2, 7, "a".repeat(64));
        var request = new MarketingRecoveryInventoryProof.Request(scoped, UUID.randomUUID(), now.getEpochSecond(),
                now.plusSeconds(18).getEpochSecond());
        var original = MarketingRecoveryInventoryProof.request(request, "market", market.getPrivate());
        assertEquals(request, MarketingRecoveryInventoryProof.verifyRequest(original, "market", market.getPublic(), now));
        var origin = new MarketingSaveLineage.Origin("41", 11, 8, "run-1", "original-request", "root-1");
        var row = new MarketingSaveLineage.AgentCommand(origin, "resume-1", null);
        var reply = MarketingRecoveryInventoryProof.response(original, List.of(row), 1, now, "agent", agent.getPrivate());
        assertEquals(List.of(row), MarketingRecoveryInventoryProof.verifyResponse(original, reply, "agent",
                agent.getPublic(), now).candidates());
        var newRequest = MarketingRecoveryInventoryProof.request(new MarketingRecoveryInventoryProof.Request(scoped,
                UUID.randomUUID(), request.issuedAt(), request.expiresAt()), "market", market.getPrivate());
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.verifyResponse(newRequest, reply, "agent",
                agent.getPublic(), now));
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class, () ->
                MarketingRecoveryInventoryProof.verifyResponse(original, reply, "agent", agent.getPublic(),
                        now.plusSeconds(19))).code());
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.verifyRequest(original, "market",
                agent.getPublic(), now));
        var tampered = new MarketingRecoveryInventoryProof.ResponseProof(
                new MarketingRecoveryInventoryProof.Response(reply.response().requestHash(), reply.response().observedAt(),
                        reply.response().candidates(), 0), reply.keyId(), reply.signature());
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.verifyResponse(original, tampered,
                "agent", agent.getPublic(), now));
        var foreign = new MarketingSaveLineage.AgentCommand(
                new MarketingSaveLineage.Origin("41", 11, 9, "foreign", "another-command", "root-2"), null, null);
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.response(original, List.of(foreign),
                0, now, "agent", agent.getPrivate()));
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.response(original, List.of(row, row),
                0, now, "agent", agent.getPrivate()));
        var returned = new MarketingReturnLineage.Pending(
                new MarketingSaveLineage.Origin("41", 11, 8, "run-1", "original-review", "review-root"),
                "decision-1", "wait-1", "approval-1", "a".repeat(64), "mwd-01234567-0123-0123-0123-0123456789ab",
                1, "b".repeat(64));
        var extended = MarketingRecoveryInventoryProof.response(original, List.of(row), List.of(returned),
                0, now, "agent", agent.getPrivate());
        assertEquals(List.of(returned), MarketingRecoveryInventoryProof.verifyResponse(original, extended, "agent",
                agent.getPublic(), now).returns());
        var stripped = new MarketingRecoveryInventoryProof.ResponseProof(
                new MarketingRecoveryInventoryProof.Response(extended.response().requestHash(), extended.response().observedAt(),
                        extended.response().candidates(), 0), extended.keyId(), extended.signature());
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.verifyResponse(original, stripped,
                "agent", agent.getPublic(), now));
        var completion = new MarketingReturnLineage.ApprovalContinuation("domain-final", "listing-wait", "dependency-1",
                "listing-result", "c".repeat(64));
        var approved = new MarketingReturnLineage.Pending(returned.origin(), returned.decision(), returned.waitMessage(),
                returned.approval(), returned.requestHash(), returned.content(), returned.revision(), returned.contentHash(), completion);
        var completed = MarketingRecoveryInventoryProof.response(original, List.of(row), List.of(approved), 0, now,
                "agent", agent.getPrivate());
        assertEquals(List.of(approved), MarketingRecoveryInventoryProof.verifyResponse(original, completed, "agent",
                agent.getPublic(), now).returns());
        var withoutCompletion = new MarketingRecoveryInventoryProof.ResponseProof(extended.response(),
                completed.keyId(), completed.signature());
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.verifyResponse(original, withoutCompletion,
                "agent", agent.getPublic(), now));
        var retained = new MarketingReturnLineage.Pending(approved.origin(), approved.decision(), approved.waitMessage(),
                approved.approval(), approved.requestHash(), approved.content(), approved.revision(), approved.contentHash(),
                completion, new MarketingReturnLineage.PriceChoice("prior-approval", "d".repeat(64)));
        var priceSigned = MarketingRecoveryInventoryProof.response(original, List.of(row), List.of(retained), 0, now,
                "agent", agent.getPrivate());
        assertEquals(List.of(retained), MarketingRecoveryInventoryProof.verifyResponse(original, priceSigned, "agent",
                agent.getPublic(), now).returns());
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.verifyResponse(original,
                new MarketingRecoveryInventoryProof.ResponseProof(completed.response(), priceSigned.keyId(), priceSigned.signature()),
                "agent", agent.getPublic(), now));
        var alias = new MarketingReturnLineage.Pending(origin, returned.decision(), returned.waitMessage(), returned.approval(),
                returned.requestHash(), returned.content(), returned.revision(), returned.contentHash());
        assertThrows(AuthzException.class, () -> MarketingRecoveryInventoryProof.response(original, List.of(row),
                List.of(alias), 0, now, "agent", agent.getPrivate()));
    }
}
