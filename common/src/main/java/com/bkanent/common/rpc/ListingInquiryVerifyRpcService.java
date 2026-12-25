package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.rag.ListingOwnerEntrustCheck;
import com.bkanent.common.rag.ListingDirectInquiryVerifyRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagContextAuthorizedListingInquiryVerifyRequest;

/** Customer-side verification of an on-sale listing before registering an inquiry. */
public interface ListingInquiryVerifyRpcService {
    ListingInquiryVerifyResponse verifyInquiryListingContext(
            RagContextAuthorizedListingInquiryVerifyRequest request, RagAuthEnvelope authentication);

    ListingInquiryVerifyResponse verifyDirectInquiry(
            ListingDirectInquiryVerifyRequest request, RagAuthEnvelope authentication, AuthzResponse authorization);

    ListingOwnerContactReadReply readOwnerContactBinding(com.bkanent.common.rag.ListingOwnerContactReadRequest request,
            RagAuthEnvelope authentication,AuthzResponse authorization,RequestBinding ingress);

    /** 单独的委托用途，复用 Customer 与 Listing 已签连接；不借用买方咨询的授权。 */
    boolean checkOwnerEntrust(ListingOwnerEntrustCheck request, RagAuthEnvelope authentication,
                              AuthzResponse authorization, RequestBinding ingress);
}
