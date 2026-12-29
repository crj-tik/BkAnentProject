package com.bkanent.listing.service;

import com.bkanent.common.authz.ListingCommissionRefundScopeReceipt;

/** 独立退款读、申请、经理决定、登记及确认短签，业务房锁内只复核同一真实请求。 */
public interface ListingCommissionRefundAuthority {
    interface Prepared {
        String proofHash();
        com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store handlerStore();
        boolean reviewEligible();
    }
    Prepared prepare(ListingCommissionRefundScopeReceipt.Target target);
    void requireCurrent(Prepared proof,ListingCommissionRefundScopeReceipt.Target target);
}
