package com.bkanent.common.rag;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * v1 canonical encoding: domain-separated typed length-prefixed UTF-8 binary, sorted map keys,
 * declared record component order, normalized decimal values, Instant seconds/nanos. Never uses
 * Jackson, Java serialization or record toString. Any change to this format requires a version bump.
 */
public final class RagCanonicalHash {
    private static final Set<Class<?>> REQUESTS = Set.of(RagSearchRequest.class, RagIndexEvent.class,
            RagStatusRequest.class, RagInspectRequest.class, RagProvisionRequest.class, RagReplayRequest.class,
            RagListingSearchRequest.class, RagListingReadRequest.class, RagAuthorizedListingReadRequest.class,
            RagAuthorizedListingBusinessSearchRequest.class, RagAuthorizedListingBusinessBatchReadRequest.class,
            RagContextAuthorizedMarketingCandidatesRequest.class, RagContextAuthorizedMarketingCandidateCheckRequest.class,
            RagContextAuthorizedMarketingCaseAlternativesRequest.class,
            RagContextAuthorizedListingBusinessBatchReadRequest.class, RagContextAuthorizedBuyerMatchReadRequest.class, RagAuthorizedBuyerMatchRecordCheck.class,
            RagAuthorizedListingBusinessCheckRequest.class, RagAuthorizedListingRecommendationCheckRequest.class,
            RagContextAuthorizedListingReadRequest.class, RagAuthorizedListingAssetWriteRequest.class,
            RagContextAuthorizedListingAssetWriteRequest.class,
            RagListingIndexRequest.class, MemoryRagSearchRequest.class,
            RagCandidateAuthorizationRequest.class, A2aBeaconBinding.class, ListingSubmissionOwnerVerifyRequest.class,
            ListingApprovalOwnerCheckRequest.class, ListingOwnerBindingVerifyRequest.class, ListingRegistrationOwnerVerifyRequest.class, ListingFormalOwnerVerifyRequest.class, ListingSigningIdentityRequest.class, ListingSigningBuyerRequest.class, ListingSigningSellerRequest.class, ListingSigningCorrectionIdentityRequest.class, ListingViewingAppointmentRequest.class,
            ListingViewingAppointmentEligibilityRequest.class,
            ListingActualViewingCheckRequest.class, ListingDirectActualViewingCheckRequest.class, ListingTemporaryAppointmentRequest.class, ListingAppointmentHistoryRequest.class, ListingDirectInquiryVerifyRequest.class, ListingOwnerEntrustCheck.class, ListingOwnerContactReadRequest.class, ListingAcceptedPublicationCheck.class, ListingTradeCaseStatusCheck.class);
    private static final Set<Class<?>> BUSINESS = Set.of(RagSearchRequest.class, RagRecallOptions.class,
            RagFusionOptions.class, RagFilter.class, RagValue.class, RagDocument.class, RagIndexEvent.class,
            RagStatusRequest.class, RagInspectRequest.class, RagProvisionRequest.class, RagReplayRequest.class,
            RagListingSearchRequest.class, RagListingReadRequest.class, RagAuthorizedListingReadRequest.class,
            RagAuthorizedListingBusinessSearchRequest.class, RagAuthorizedListingBusinessBatchReadRequest.class,
            RagContextAuthorizedMarketingCandidatesRequest.class,
            RagAuthorizedListingBusinessCheckRequest.class, RagAuthorizedListingRecommendationCheckRequest.class,
            RagContextAuthorizedListingReadRequest.class, RagAuthorizedListingAssetWriteRequest.class,
            RagContextAuthorizedListingAssetWriteRequest.class, RagListingIndexRequest.class, MemoryRagSearchRequest.class,
            RagCandidateAuthorizationRequest.class, RagCandidateReference.class, A2aBeaconBinding.class,
            com.bkanent.common.listing.ListingBusinessSearchRequest.class,
            com.bkanent.common.listing.ListingSnapshotBatchReadRequest.class,
            com.bkanent.common.listing.ListingSnapshotCheckRequest.class,
            com.bkanent.common.listing.ListingSourceVersionRef.class,
            com.bkanent.common.listing.ListingRef.class);

    private RagCanonicalHash() { }

    /** 签名结果绑定原命令摘要，不能把不匹配回执改成匹配。 */
    public static String listingApprovalOwnerProofHash(String requestHash, boolean matches) {
        return hash(encode("rag.listing-approval-owner-check-proof.v1", List.of(requestHash, matches), false));
    }

    /** 物理房归属核验结果签名包含实际原命令及证据标识，不能把未核实改成已核实。 */
    public static String listingFormalOwnerProofHash(String requestHash,boolean accessible,String attestationRef,Long sourceIdentityRevision) {
        return hash(encode("rag.listing-formal-owner-proof.v1",Arrays.asList(requestHash,accessible,attestationRef,sourceIdentityRevision),false));
    }

    public static String listingOwnerContactProofHash(String original,com.bkanent.common.rpc.ListingOwnerContactReadReply reply) {
        var rows=reply.owned().stream().map(x->Arrays.asList(x.listingId(),x.version(),x.title(),x.status())).toList();
        return hash(encode("listing.owner-contact.proof.v1",List.of(original,reply.requestId(),reply.listingId(),reply.version(),
                reply.sourceId(),reply.companyId(),reply.currentActor(),reply.currentBroker(),reply.own(),reply.canCorrect(),rows),false));
    }

    /** 本次实际源回应绑定原请求及每个当前/不可用状态，旧缓存不能成为本次复查回执。 */
    public static String buyerMatchReplyHash(String requestHash,com.bkanent.common.listing.ListingBuyerMatchRead.Reply reply){
        var items=reply.items().stream().map(item->{
            var snapshot=item.snapshot();
            return Arrays.asList(item.listingRef().sourceSystem(),item.listingRef().sourceId(),item.status().name(),
                    snapshot==null?null:snapshot.revision(),snapshot==null?null:snapshot.contentHash(),
                    snapshot==null?null:snapshot.observedAt().toString());
        }).toList();
        return hash(encode("rag.buyer-match-source-reply.v1",Arrays.asList(requestHash,reply.requestId(),items,reply.nextCursor()),false));
    }

    /** Search omission and explicit effective defaults share a hash; all explicit illegal values reject. */
    public static String requestHash(Object request) {
        RagContract.require(request != null && REQUESTS.contains(request.getClass()), "request");
        if (request instanceof RagSearchRequest search) request = search.normalized();
        if (request instanceof ListingTradeCaseStatusCheck check) {
            return hash(encode("rag.listing-trade-case-status.v1", List.of(check.requestId(),check.company(),
                    check.author(),check.listing(),check.listingVersion(),check.basisRef()),false));
        }
        if (request instanceof ListingAcceptedPublicationCheck check) {
            return hash(encode(check.version()==2?"rag.listing-accepted-site-display-check.v1":"rag.listing-accepted-publication-check.v1",
                    List.of(check.version(),check.requestId(),
                    check.applicationId(),check.commandId(),check.company(),check.department(),check.issuer(),
                    check.applicant(),check.listing(),check.listingVersion(),check.sourceHash(),check.authorizationEvidenceHash(),
                    check.ingressHash(),check.credentialDigest()),false));
        }
        if(request instanceof ListingOwnerContactReadRequest check) {
            return hash(encode("listing.owner-contact.read.v1",List.of(check.version(),check.requestId(),check.listingId(),
                    check.sourceIds(),check.correction(),check.authorizationEvidenceHash(),check.ingressHash(),check.credentialDigest()),false));
        }
        if (request instanceof ListingOwnerEntrustCheck check) {
            return hash(encode("listing.owner-entrust-check.v1", List.of(check.contractVersion(), check.requestId(),
                    check.customerId(), check.ownerUserId(), check.entrustId(), check.listingId(),
                    check.authorizationEvidenceHash(), check.ingressHash(), check.credentialDigest()), false));
        }
        if (request instanceof ListingDirectInquiryVerifyRequest inquiry) {
            return hash(encode("rag.listing-direct-inquiry-verify.v1", List.of(inquiry.contractVersion(),
                    inquiry.requestId(), inquiry.listingId(), inquiry.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingApprovalOwnerCheckRequest approval) {
            return hash(encode("rag.listing-approval-owner-check.v1", List.of(approval.contractVersion(),
                    approval.requestId(), approval.companyId(), approval.listingId(), approval.applicationId(),
                    approval.submittedVersion(), approval.reviewRequestId(), approval.ownerCustomerId(),
                    approval.ownerIdentityRevision(), approval.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingSubmissionOwnerVerifyRequest submission) {
            return hash(encode("rag.listing-submission-owner-verify.v2", List.of(submission.contractVersion(),
                    submission.purpose(), submission.requestId(), submission.submissionRequestId(), submission.listingId(),
                    submission.listingVersion(), submission.ownerCustomerId(), submission.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingOwnerBindingVerifyRequest binding) {
            return hash(encode("rag.listing-owner-binding-verify.v2", List.of(binding.contractVersion(),
                    binding.requestId(), binding.changeRequestId(), binding.listingId(), binding.listingVersion(),
                    binding.ownerCustomerId(), binding.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingFormalOwnerVerifyRequest formal) {
            return hash(encode("rag.listing-formal-owner-check.v1",Arrays.asList(formal.contractVersion(),formal.requestId(),
                formal.operation(),formal.commandId(),formal.factsHash(),formal.listingId(),formal.listingVersion(),
                formal.ownerCustomerId(),formal.companyId(),formal.authorizationEvidenceHash()),false));
        }
        if (request instanceof ListingRegistrationOwnerVerifyRequest registration) {
            return hash(encode("rag.listing-registration-owner-verify.v2", List.of(registration.contractVersion(),
                    registration.requestId(), registration.registrationCommandId(), registration.registrationFactsHash(),
                    registration.ownerCustomerId(), registration.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingSigningIdentityRequest signing) {
            String original = hash(encode("rag.listing-signing-identity.v1", List.of(signing.contractVersion(), signing.requestId(),
                    signing.commandId(), signing.listingId(), signing.listingVersion(), signing.buyerProfileId(),
                    signing.sellerProfileId(), signing.authorizationEvidenceHash()), false));
            return signing.project()==null?original:signing.project().proofHash(original,signing.listingId(),Long.toString(signing.listingVersion()));
        }
        if (request instanceof ListingSigningBuyerRequest signing) {
            String original = hash(encode("rag.listing-signing-buyer.v1", List.of(signing.contractVersion(), signing.requestId(),
                    signing.commandId(), signing.listingId(), signing.listingVersion(), signing.collaborationId(),
                    signing.collaborationVersion(), signing.buyerProfileId(), signing.authorizationEvidenceHash()), false));
            return signing.project()==null?original:signing.project().proofHash(original,signing.listingId(),Long.toString(signing.listingVersion()));
        }
        if (request instanceof ListingSigningSellerRequest signing) {
            return hash(encode("rag.listing-signing-seller.v1", List.of(signing.contractVersion(), signing.requestId(),
                    signing.commandId(), signing.listingId(), signing.listingVersion(), signing.collaborationId(),
                    signing.collaborationVersion(), signing.sellerProfileId(), signing.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingSigningCorrectionIdentityRequest signing) {
            return hash(encode("rag.listing-signing-correction-own-party.v1", List.of(signing.contractVersion(), signing.requestId(),
                    signing.listingId(), signing.listingVersion(), signing.signingId(), signing.registrationRevision(), signing.proposalId(),
                    signing.proposalVersion(), signing.snapshotHash(), signing.sellerSide(), signing.profileId(), signing.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingDirectActualViewingCheckRequest direct) {
            return hash(encode("rag.listing-direct-actual-viewing-check.v1", List.of(direct.contractVersion(),
                    direct.requestId(), direct.listingId(), direct.expectedListingVersion(),
                    direct.occurredMs(), direct.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingActualViewingCheckRequest viewing) {
            return hash(encode("rag.listing-actual-viewing-check.v1", List.of(viewing.contractVersion(),
                    viewing.requestId(), viewing.listingId(), viewing.occurredMs(), viewing.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingAppointmentHistoryRequest history) {
            return hash(encode("rag.listing-appointment-history.v1", List.of(history.contractVersion(), history.requestId(),
                    history.temporaryBuyerRef(), history.limit(), history.after(), history.archiveEvidenceHash(),
                    history.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingTemporaryAppointmentRequest appointment) {
            return hash(encode("rag.listing-temporary-appointment.v1", List.of(appointment.contractVersion(),
                    appointment.requestId(), appointment.commandId(), appointment.listingId(), appointment.expectedListingVersion(),
                    appointment.temporaryBuyerRef(), appointment.plannedMs(), appointment.authorizationEvidenceHash()), false));
        }
        if (request instanceof ListingViewingAppointmentEligibilityRequest eligible) {
            return hash(encode("rag.formal-viewing-appointment-eligibility.v1",List.of(eligible.contractVersion(),
                    eligible.requestId(),eligible.listingId(),eligible.inquiryId(),eligible.authorizationEvidenceHash()),false));
        }
        if (request instanceof ListingViewingAppointmentRequest appointment) {
            return hash(encode("rag.listing-viewing-appointment.v1", List.of(appointment.contractVersion(), appointment.requestId(),
                    appointment.commandId(), appointment.listingId(), appointment.expectedListingVersion(), appointment.inquiryId(),
                    appointment.plannedMs(), appointment.authorizationEvidenceHash()), false));
        }
        if (request instanceof RagAuthorizedListingReadRequest authorizedRead) {
            return hash(encode("rag.authorized-listing-read.v1", Arrays.asList(authorizedRead.contractVersion(),
                    authorizedRead.request(), authorizedRead.authorizationEvidenceHash()), false));
        }
        if (request instanceof RagAuthorizedListingBusinessSearchRequest authorizedSearch) {
            return hash(encode("rag.authorized-listing-business-search.v1", Arrays.asList(
                    authorizedSearch.contractVersion(), authorizedSearch.requestId(), authorizedSearch.request(),
                    authorizedSearch.authorizationEvidenceHash()), false));
        }
        if (request instanceof RagAuthorizedListingBusinessBatchReadRequest authorizedRead) {
            return hash(encode("rag.authorized-listing-business-batch-read.v1", Arrays.asList(
                    authorizedRead.contractVersion(), authorizedRead.requestId(), authorizedRead.request(),
                    authorizedRead.authorizationEvidenceHash()), false));
        }
        if(request instanceof RagAuthorizedBuyerMatchRecordCheck check){
            var q=check.query();
            var refs=q.refs().stream().map(x->List.of(x.listingRef().sourceSystem(),x.listingRef().sourceId(),x.revision(),x.contentHash())).toList();
            return hash(encode(check.history()?"rag.authorized-buyer-match-history-check.v1":"rag.authorized-buyer-match-record-check.v1",Arrays.asList(check.contractVersion(),check.requestId(),
                    check.customerId(),check.matchOperation(),q.districtCode(),q.budgetUpperYuan(),q.cursor(),q.bedrooms(),q.livingRooms(),q.projectKey()==null?refs:List.of("project:v1",q.projectKey(),refs),
                    check.authorizationEvidenceHash()),false));
        }
        if(request instanceof RagContextAuthorizedBuyerMatchReadRequest read){
            var q=read.query();
            var refs=q.refs().stream().map(x->List.of(x.listingRef().sourceSystem(),x.listingRef().sourceId(),x.revision(),x.contentHash())).toList();
            return hash(encode("rag.context-authorized-buyer-match-read.v1",Arrays.asList(read.contractVersion(),read.requestId(),
                    read.customerId(),read.matchOperation(),q.districtCode(),q.budgetUpperYuan(),q.cursor(),q.bedrooms(),q.livingRooms(),q.projectKey()==null?refs:List.of("project:v1",q.projectKey(),refs),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(read.authorizationContext()),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(read.freshness())),false));
        }
        if (request instanceof RagContextAuthorizedMarketingCandidatesRequest candidates) {
            return hash(encode("rag.context-authorized-marketing-candidates.v1", Arrays.asList(
                    candidates.contractVersion(), candidates.requestId(), candidates.queryJson(),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(candidates.authorizationContext()),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(candidates.freshness())), false));
        }
        if (request instanceof RagContextAuthorizedMarketingCandidateCheckRequest check) {
            var input = check.input();
            return hash(encode("rag.context-authorized-marketing-candidate-check.v1", List.of(check.contractVersion(),
                    check.requestId(), input.listingRef().sourceSystem(), input.listingRef().sourceId(), input.marketingUse(),
                    input.expectedListingVersion(), input.expectedBasisRef(),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(check.authorizationContext()),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(check.freshness())), false));
        }
        if (request instanceof RagContextAuthorizedMarketingCaseAlternativesRequest check) {
            var input = check.input();
            return hash(encode("rag.context-authorized-marketing-case-alternatives.v1", List.of(check.contractVersion(),
                    check.requestId(), input.listingRef().sourceSystem(), input.listingRef().sourceId(), input.marketingUse(),
                    input.expectedListingVersion(), input.expectedBasisRef(),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(check.authorizationContext()),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(check.freshness())), false));
        }
        if (request instanceof RagContextAuthorizedListingBusinessBatchReadRequest authorizedRead) {
            return hash(encode("rag.context-authorized-listing-business-batch-read.v1", Arrays.asList(
                    authorizedRead.contractVersion(), authorizedRead.requestId(), authorizedRead.request(),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(
                            authorizedRead.authorizationContext()),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(authorizedRead.freshness())), false));
        }
        if(request instanceof RagAuthorizedListingRecommendationCheckRequest check){
            return hash(encode("rag.authorized-listing-recommendation-check.v1",Arrays.asList(check.contractVersion(),
                    check.requestId(),check.request(),check.authorizationEvidenceHash()),false));
        }
        if (request instanceof RagAuthorizedListingBusinessCheckRequest authorizedCheck) {
            return hash(encode("rag.authorized-listing-business-check.v1", Arrays.asList(
                    authorizedCheck.contractVersion(), authorizedCheck.requestId(), authorizedCheck.request(),
                    authorizedCheck.authorizationEvidenceHash()), false));
        }
        if (request instanceof RagContextAuthorizedListingReadRequest authorizedRead) {
            return hash(encode("rag.context-authorized-listing-read.v1", Arrays.asList(
                    authorizedRead.contractVersion(), authorizedRead.request(),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(
                            authorizedRead.authorizationContext()),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(authorizedRead.freshness())), false));
        }
        if (request instanceof RagAuthorizedListingAssetWriteRequest authorizedWrite) {
            return hash(encode("rag.authorized-listing-asset-write.v1", Arrays.asList(
                    authorizedWrite.contractVersion(), authorizedWrite.request(),
                    authorizedWrite.authorizationEvidenceHash()), false));
        }
        if (request instanceof RagContextAuthorizedListingAssetWriteRequest authorizedWrite) {
            return hash(encode("rag.context-authorized-listing-asset-write.v1", Arrays.asList(
                    authorizedWrite.contractVersion(), authorizedWrite.request(),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(
                            authorizedWrite.authorizationContext()),
                    com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(authorizedWrite.freshness())), false));
        }
        if (request instanceof MemoryRagSearchRequest memory) {
            request = new MemoryRagSearchRequest(memory.search().normalized(), memory.topK(),
                    memory.minimumSemanticRelevance(), memory.halfLifeDays());
        }
        if (request instanceof RagCandidateAuthorizationRequest authorization) {
            request = new RagCandidateAuthorizationRequest(authorization.contractVersion(),
                    authorization.search().normalized(), authorization.candidates());
        }
        return hash(encode("rag.request.v1", request, false));
    }

    public static String documentHash(RagIndexOperation operation, RagDocument document) {
        RagContract.require(operation != null && (operation == RagIndexOperation.UPSERT ? document != null : document == null), "document");
        return hash(encode("rag.document.v1", Arrays.asList(operation, document), false));
    }

    /** Transport identities/timestamps do not change a document revision's canonical payload. */
    public static String eventPayloadHash(RagIndexEvent event) {
        RagContract.require(event != null, "event");
        return hash(encode("rag.event-payload.v1", Arrays.asList(event.contractVersion(), event.spaceId(),
                event.documentId(), event.revision(), event.schemaVersion(), event.operation(),
                event.contentHash(), event.document()), false));
    }

    /** Auth provider hashes facts before attaching its response attestation, avoiding a signing cycle. */
    public static String principalHash(AuthRagPrincipal principal) {
        RagContract.require(principal != null, "principal");
        if (principal.authorizationVersion() == AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION) {
            return hash(encode("rag.principal.v2", Arrays.asList(principal.userId(), principal.roleCode(),
                    principal.accountActive(), principal.roleActive(), principal.expiresAtEpochSecond(),
                    principal.authorizationVersion(), principal.permissionRevision(), principal.credentialEpoch(),
                    principal.businessAdmin(), principal.roles(), principal.permissions()), false));
        }
        return hash(encode("rag.principal.v1", Arrays.asList(principal.userId(), principal.roleCode(),
                principal.accountActive(), principal.roleActive(), principal.expiresAtEpochSecond()), false));
    }

    /** Used directly as the RESOLVE_PRINCIPAL request hash; null represents no user credentials. */
    public static String credentialDigest(RagCredentialContext credentials) {
        if (credentials == null) return null;
        return hash(encode("rag.credential.v2", Arrays.asList(credentials.beacon() == null ? "access" : "a2a-beacon",
                credentials.beacon() == null ? credentials.accessToken() : credentials.beacon()), false));
    }

    static byte[] envelopeBytes(RagAuthEnvelope envelope) {
        return encode("rag.auth.v1", Arrays.asList(envelope.contractVersion(), envelope.keyId(), envelope.audience(),
                envelope.callerService(), envelope.operation(), envelope.requestId(), envelope.requestHash(),
                envelope.actorMode(), envelope.actorId(), envelope.issuedAtEpochSecond(),
                envelope.expiresAtEpochSecond(), envelope.credentialDigest()), false);
    }

    static byte[] scopeBytes(RagAuthorizationScope scope) {
        if (scope.authorizationVersion() == AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION) {
            return encode("rag.scope.v4", Arrays.asList(scope.contractVersion(), scope.keyId(), scope.issuerService(),
                    scope.ownerDomain(), scope.spaceId(), scope.actorId(), scope.operation(), scope.requestHash(),
                    scope.policyVersion(), scope.issuedAtEpochSecond(), scope.expiresAtEpochSecond(), scope.ownerId(),
                    scope.allowedResourceIds(), scope.activeOnly(), scope.businessWideRead(), scope.authorizationVersion(),
                    scope.permissionRevision(), scope.credentialEpoch(), scope.businessAdmin(), scope.operationCode(),
                    authorizationEvidenceHash(scope)), false);
        }
        return encode("rag.scope.v2", Arrays.asList(scope.contractVersion(), scope.keyId(), scope.issuerService(),
                scope.ownerDomain(), scope.spaceId(), scope.actorId(), scope.operation(), scope.requestHash(),
                scope.policyVersion(), scope.issuedAtEpochSecond(), scope.expiresAtEpochSecond(),
                scope.ownerId(), scope.allowedResourceIds(), scope.activeOnly(), scope.businessWideRead()), false);
    }

    /** The owner HMAC commits to the exact Auth-issued facts/context used for this request. */
    private static String authorizationEvidenceHash(RagAuthorizationScope scope) {
        AuthRagPrincipal principal = scope.authPrincipal();
        com.bkanent.common.authz.AuthzResponse context = scope.authorizationContext();
        RagContract.require(!(principal != null && context != null), "authorizationEvidence");
        if (principal == null && context == null) return null;
        if (principal != null) {
            RagContract.require(principal.attestation() != null && principal.attestation().signature() != null,
                    "authorizationEvidence");
            RagAuthEnvelope attestation = principal.attestation();
            String signedAttestation = hash(encode("rag.signed-envelope.v1",
                    Arrays.asList(hash(envelopeBytes(attestation)), attestation.signature()), false));
            return hash(encode("rag.auth-principal-evidence.v1",
                    Arrays.asList(principalHash(principal), signedAttestation), false));
        }
        var snapshot = context.snapshot();
        RagContract.require(snapshot.signature() != null, "authorizationEvidence");
        String signedSnapshot = hash(encode("rag.signed-authz-snapshot.v1", Arrays.asList(
                com.bkanent.common.authz.AuthzCanonicalHash.snapshotHash(snapshot), snapshot.algorithm(),
                snapshot.keyId(), snapshot.signature()), false));
        return hash(encode("rag.authz-context-evidence.v1", Arrays.asList(signedSnapshot,
                com.bkanent.common.authz.AuthzCanonicalHash.signedContextHash(context.context()),
                com.bkanent.common.authz.AuthzCanonicalHash.signedFreshnessHash(context.freshness())), false));
    }

    private static byte[] encode(String domain, Object value, boolean ignored) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            writeString(output, domain);
            write(output, value);
            output.flush();
            return bytes.toByteArray();
        } catch (IOException | ReflectiveOperationException e) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "canonicalPayload");
        }
    }

    private static void write(DataOutputStream output, Object value) throws IOException, ReflectiveOperationException {
        if (value == null) {
            output.writeByte(0);
        } else if (value instanceof String text) {
            output.writeByte(1);
            writeString(output, text);
        } else if (value instanceof Boolean bool) {
            output.writeByte(2);
            output.writeBoolean(bool);
        } else if (value instanceof Number number) {
            output.writeByte(3);
            try {
                BigDecimal decimal = new BigDecimal(number.toString());
                RagContract.require(Math.abs((long) decimal.scale()) <= 1000 && decimal.precision() <= 128, "number");
                writeString(output, decimal.signum() == 0 ? "0" : decimal.stripTrailingZeros().toPlainString());
            } catch (NumberFormatException e) {
                throw new RagException(RagErrorCode.INVALID_ARGUMENT, "number");
            }
        } else if (value instanceof Instant instant) {
            output.writeByte(4);
            output.writeLong(instant.getEpochSecond());
            output.writeInt(instant.getNano());
        } else if (value instanceof Enum<?> enumeration && enumeration.getDeclaringClass().getPackageName().equals(RagContract.class.getPackageName())) {
            output.writeByte(5);
            writeString(output, enumeration.getDeclaringClass().getSimpleName());
            writeString(output, enumeration.name());
        } else if (value instanceof List<?> list) {
            output.writeByte(6);
            output.writeInt(list.size());
            for (Object item : list) write(output, item);
        } else if (value instanceof Map<?, ?> map) {
            output.writeByte(7);
            RagContract.require(map.keySet().stream().allMatch(String.class::isInstance), "map");
            List<String> keys = map.keySet().stream().map(String.class::cast).sorted().toList();
            output.writeInt(keys.size());
            for (String key : keys) {
                writeString(output, key);
                write(output, map.get(key));
            }
        } else if (BUSINESS.contains(value.getClass())) {
            output.writeByte(8);
            writeString(output, value.getClass().getSimpleName());
            RecordComponent[] components = value.getClass().getRecordComponents();
            output.writeInt(components.length);
            for (RecordComponent component : components) {
                writeString(output, component.getName());
                write(output, component.getAccessor().invoke(value));
            }
        } else {
            // Deny credentials, keys, auth envelopes and arbitrary objects, including nested ones.
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "canonicalPayload");
        }
    }

    private static void writeString(DataOutputStream output, String value) throws IOException {
        try {
            ByteBuffer buffer = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            output.writeInt(bytes.length);
            output.write(bytes);
        } catch (CharacterCodingException e) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "canonicalText");
        }
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
