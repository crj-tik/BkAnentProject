package com.bkanent.common.authz;

/** Customer 只接受同案独立用途的脱敏查询；没有公开入站路由。 */
public interface HandoffIsolatedFirstViewCustomerRpc {
    MarketingHandoffFirstView.Proof preview(MarketingHandoffFirstView.Offer offer,MarketingHandoffFirstView.Permit permit);
}
