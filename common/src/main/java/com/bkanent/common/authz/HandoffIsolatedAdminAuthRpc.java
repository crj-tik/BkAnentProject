package com.bkanent.common.authz;

import java.util.UUID;

/** 仅隔离的登记和同案首看发行，不支持授予角色、签收或业务过户。 */
public interface HandoffIsolatedAdminAuthRpc {
    String GROUP="handoff-isolated-admin-v1";
    String VERSION="1.0";
    record Administration(MarketingHandoffIdentityCommand command,RequestBinding original,String credentialDigest,AuthzResponse ingress) implements java.io.Serializable {
        @Override public String toString() { return "HandoffIsolatedAdministration[受限]"; }
    }
    MarketingHandoffIdentityReceipt duty(Administration request,CallerProof proof);
    MarketingHandoffEffectiveMove.VerifiedAssignment assign(Administration request,CallerProof proof);
    MarketingHandoffFirstView.Permit firstView(Administration request,MarketingHandoffFirstView.Offer offer);
    MarketingHandoffFirstView.Live live(Administration request,MarketingHandoffFirstView.Offer offer,
                                       MarketingHandoffFirstView.Permit permit,UUID challenge);
}
