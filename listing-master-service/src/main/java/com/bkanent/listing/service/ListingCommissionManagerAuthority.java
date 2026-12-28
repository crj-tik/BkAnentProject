package com.bkanent.listing.service;

/** 管理者必须通过 Auth 当前同店精确业务范围。外部核验不占本域写锁。 */
public interface ListingCommissionManagerAuthority {
    interface Prepared {}
    Prepared prepare(ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler currentHandler);
    void requireCurrent(Prepared prepared,ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler currentHandler);
    default boolean canReview(ListingCommissionAuthority.Target target,ListingCommissionAuthority.Handler currentHandler) {
        var proof=prepare(target,currentHandler);
        if(proof==null)return false;
        requireCurrent(proof,target,currentHandler);
        return true;
    }
}
