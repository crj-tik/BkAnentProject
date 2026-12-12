package com.bkanent.common.authz;

/** Auth 内部窄查询，仅返回短时签名人员事实，不授予在岗或交接办理权限。 */
public interface MarketingHandoffIdentityRpc {
    MarketingHandoffIdentityReceipt check(MarketingHandoffIdentityCommand command, RequestBinding original,
                                         String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException;
}
