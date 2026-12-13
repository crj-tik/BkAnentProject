package com.bkanent.common.authz;

/** 只用于专用交接核对，不承载通用 Listing 请求；默认没有导出端。 */
@FunctionalInterface
public interface ListingHandoffTransferRpc {
    ListingHandoffTransferReceipt check(ListingHandoffTransferRequest request, RequestBinding original,
            String credentialDigest, AuthzResponse ingress, CallerProof proof);
}
