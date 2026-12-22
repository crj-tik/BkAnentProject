package com.bkanent.listing.service;

import com.bkanent.common.authz.HrHandoffStoreContinuation;
import com.bkanent.common.listing.ListingSnapshotBatchReadItem;
import java.util.function.LongFunction;

/** 对已接收原挂牌的本案实际新稿，只读既有最小 Snapshot。 */
public interface ListingHrStoreContinuation {
    ListingSnapshotBatchReadItem read(HrHandoffStoreContinuation target,String purpose,LongFunction<ListingSnapshotBatchReadItem> readFrozen);
}
