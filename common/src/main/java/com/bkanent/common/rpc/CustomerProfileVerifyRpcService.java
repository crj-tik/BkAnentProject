package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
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

    /** 首次登记专用，不以虚构房源或会话编号调用既有协议。 */
    default ListingSubmissionOwnerVerifyReceipt verifyForListingRegistration(ListingRegistrationOwnerVerifyRequest request,
                                                                             RagAuthEnvelope authentication,
                                                                             AuthzResponse authorization) {
        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
