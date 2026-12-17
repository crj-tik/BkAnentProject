package com.bkanent.common.authz;

import java.util.UUID;

/** 只为正在执行的确切预览复核双活票，不能查询其他案或凭此办理交接。 */
public interface HandoffIsolatedFirstViewMarketingRpc {
    MarketingHandoffFirstView.LivePair live(MarketingHandoffFirstView.Offer offer,MarketingHandoffFirstView.Permit permit,
                                           UUID challenge,String customerProof);
}
