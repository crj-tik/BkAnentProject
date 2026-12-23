package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.SigningRegistrationQualification;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.ListingSigningSellerRequest;
import com.bkanent.common.rag.ListingSigningCorrectionIdentityRequest;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagAuthEnvelope;

/** Private Listing→Customer RPC; never takes or returns document data. */
public interface ListingSigningIdentityRpcService {
    ListingSigningIdentityReceipt precheck(ListingSigningIdentityRequest request, RagAuthEnvelope envelope, AuthzResponse authorization);

    /** 单侧协作核验不沿用旧双档案预检方法。 */
    ListingSigningBuyerReceipt checkOwnBuyer(ListingSigningBuyerRequest request, RagAuthEnvelope envelope,
                                            AuthzResponse authorization) throws RagException;

    /** 只核 Listing 从当前绑定取得的业主，不查询另一侧。 */
    ListingSigningSellerReceipt checkOwnSeller(ListingSigningSellerRequest request, RagAuthEnvelope envelope,
                                              AuthzResponse authorization) throws RagException;

    /** 只核已受理候补中的正式双方档案是否与原凭据相同，绝不下发档案。 */
    default com.bkanent.common.authz.SigningWaitlistQualification.SignedResult checkSigningWaitlistFacts(
            com.bkanent.common.authz.SigningWaitlistQualification.Target target,com.bkanent.common.authz.CallerProof proof) {
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 双侧现时资格；只返回同笔限时签名结论，不返回档案事实。 */
    RagAuthEnvelope checkRegistrationQualification(SigningRegistrationQualification.Request request,
            SigningRegistrationQualification.Grant grant, RagAuthEnvelope envelope, AuthzResponse authorization) throws RagException;

    /** 对精确补正快照复核双方现时核验，只返回签名结论。 */
    RagAuthEnvelope checkCorrectionQualification(SigningRegistrationQualification.CorrectionRequest request,
            SigningRegistrationQualification.Grant grant, RagAuthEnvelope envelope, AuthzResponse authorization) throws RagException;

    /** 补正只用当前调用人核验其本侧的正式档案。 */
    ListingSigningCorrectionIdentityReceipt checkOwnCorrectionParty(ListingSigningCorrectionIdentityRequest request,
            RagAuthEnvelope envelope, AuthzResponse authorization) throws RagException;
}
