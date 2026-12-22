package com.bkanent.listing.service;

/** 仅隔离同案实际预约被准备时保护所依赖的挂牌事实；不附带房源授权。 */
public interface ListingHrAppointmentParentFence {
    void requireUnreserved(long listingId);
}
