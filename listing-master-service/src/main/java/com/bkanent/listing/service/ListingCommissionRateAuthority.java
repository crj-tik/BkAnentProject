package com.bkanent.listing.service;

import com.bkanent.common.authz.ListingCommissionRateStoreReceipt;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;

/** 真实当前任职短签在锁外取得，锁内只重核同一目标及期限。 */
public interface ListingCommissionRateAuthority {
    interface Prepared {
        ListingRegistrationDayStoreReceipt.Store handlerStore();
        String proofHash();
        boolean reviewEligible();
        ListingCommissionRateStoreReceipt.SupervisorBinding supervisor();
    }
    Prepared prepare(ListingCommissionRateStoreReceipt.Target target);
    void requireCurrent(Prepared prepared,ListingCommissionRateStoreReceipt.Target target);
}
