package com.bkanent.common.rag;

import com.bkanent.common.authz.SigningRegistrationQualification;
import java.io.Serializable;

/** 只用于核本人的一侧档案；加签内容包含确切补正快照。 */
public record ListingSigningCorrectionIdentityRequest(int contractVersion, String requestId, long listingId,
        long listingVersion, String signingId, long registrationRevision, String proposalId, long proposalVersion,
        String snapshotHash, boolean sellerSide, long profileId, String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;
    public static final String OPERATION = SigningRegistrationQualification.CONFIRM_CORRECTION;
    public static final String IDENTITY = SigningRegistrationQualification.IDENTITY;
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";

    public ListingSigningCorrectionIdentityRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(listingId > 0 && listingVersion >= 0 && registrationRevision > 0
                && proposalVersion > 0 && profileId > 0, "correctionSubject");
        RagContract.require(signingId != null && signingId.matches(UUID)
                && proposalId != null && proposalId.matches(UUID), "correctionReferences");
        RagContract.require(snapshotHash != null && snapshotHash.matches("[0-9a-f]{64}")
                && authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"), "correctionDigests");
    }
    @Override public String toString() { return "ListingSigningCorrectionIdentityRequest[REDACTED]"; }
}
