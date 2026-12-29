package com.bkanent.listing.service;

/**
 * 仅依据已验证的当前同侧经办和当前店管理范围授权，不以金额或原归因店反推权限。
 * 外部权威不可用时默认拒绝经理和接手人写入。
 */
public interface ListingCommissionAuthority {
    record Target(String commissionId,long listingId,String signingId,String completionRef,String feeSide,
                  long companyId,long originalActor,long originalBroker,long originalStoreOrg,
                  long version,String commissionDataHash) {}
    record Handler(long actor,long broker) {}

    default void beforeGeneration(long company,long buyerUser,long sellerUser){}
    default void afterGeneration(Target target){}
    Handler currentHandler(Target target);
    default Handler currentHandler(Target target,boolean write){return currentHandler(target);}
    /** 仅原已确认侧的真实退款责任，不能复用作废后禁止旧确认的写入口。无真实专用权威暂拒写。 */
    default Handler currentRefundHandler(Target target,boolean write){
        if(write)throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return currentHandler(target);
    }

}
