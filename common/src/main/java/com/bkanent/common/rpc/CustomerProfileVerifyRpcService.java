package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.listing.StudioListingApplication;
import com.bkanent.common.rag.ListingOwnerBindingVerifyRequest;
import com.bkanent.common.rag.ListingApprovalOwnerCheckRequest;
import com.bkanent.common.rag.ListingRegistrationOwnerVerifyRequest;
import com.bkanent.common.rag.ListingSubmissionOwnerVerifyRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagContextAuthorizedCustomerProfileVerifyRequest;

/** Listing-side verification of an owner profile before registering a listing. */
public interface CustomerProfileVerifyRpcService {
    /** 仅可核验当前房源管理行上读出的业主；绝不回退到原 HTTP 或通用档案读。 */
    default StudioListingApplication.OwnerReply verifyStudioListingApplicationOwner(
            StudioListingApplication.OwnerCheck request, RagAuthEnvelope listingEnvelope,
            StudioListingApplication.Delegation delegation) {
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 只核实原正式卖方证明，不返回客户身份原文。 */
    default com.bkanent.common.interview.OwnerTradeInterview.OwnerReply verifyOwnerTradeInterview(
            com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest request,RagAuthEnvelope authentication,AuthzResponse authorization){
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    /** V3 仅重新核验本次明确指定的原成交；未升级提供方默认拒绝。 */
    default com.bkanent.common.interview.OwnerTradeInterview.OwnerReply verifyStudioOwnerTradeSource(
            com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest request,RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.interview.StudioOwnerTrade.Access access){
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    CustomerProfileVerifyResponse verifyOwnerProfileContext(
            RagContextAuthorizedCustomerProfileVerifyRequest request, RagAuthEnvelope authentication);

    /** The HTTP submission proof must never fall back to the legacy execution-bound profile read. */
    default ListingSubmissionOwnerVerifyReceipt verifyForListingSubmission(ListingSubmissionOwnerVerifyRequest request,
                                                                          RagAuthEnvelope authentication,
                                                                          AuthzResponse authorization) {
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 真实性审核专用的当前身份修订比对，不授予 Customer 通用读取能力。 */
    default ListingApprovalOwnerCheckReceipt verifyForListingApprovalOwner(ListingApprovalOwnerCheckRequest request,
                                                                            RagAuthEnvelope authentication,
                                                                            AuthzResponse authorization) {
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** Same v2 receipt format, with a distinct request type, hash domain and exact binding operation. */
    default ListingSubmissionOwnerVerifyReceipt verifyForListingOwnerBinding(ListingOwnerBindingVerifyRequest request,
                                                                             RagAuthEnvelope authentication,
                                                                             AuthzResponse authorization) {
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 物理房原业务绑定仅核实本次已有 OWNER 访问权限及当前正式身份证据，不返回身份资料。 */
    default ListingFormalOwnerVerifyReceipt verifyForListingFormalOwner(
            com.bkanent.common.rag.ListingFormalOwnerVerifyRequest request,
            RagAuthEnvelope authentication, AuthzResponse authorization) {
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 首次登记专用，不以虚构房源或会话编号调用既有协议。 */
    default ListingSubmissionOwnerVerifyReceipt verifyForListingRegistration(ListingRegistrationOwnerVerifyRequest request,
                                                                             RagAuthEnvelope authentication,
                                                                             AuthzResponse authorization) {
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
