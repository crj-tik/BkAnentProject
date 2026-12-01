package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties;
import org.springframework.stereotype.Component;

/** 管理员身份、精确操作及服务端房源范围分别校验，不能由 .all 或同店推断。 */
@Component
public class ListingApplicationReviewAuthorization {
    public static final String OPERATION = "listing.application.review";

    private final ListingApplicationReviewScopeProperties properties;

    public ListingApplicationReviewAuthorization(ListingApplicationReviewScopeProperties properties) {
        this.properties = properties;
    }

    public void require(long listingId, Long ownerUserId, Long brokerId) {
        AuthzRequestScope.requireOperation(OPERATION);
        if (!AuthzRequestScope.businessAdmin() || listingId <= 0) throw denied();
        long actor = AuthzRequestScope.actorId();
        // 每次调用重新读取当前服务端不可变范围快照；批准事务中还需以锁内当前归属再次调用。
        for (var grant : properties.getGrants()) {
            if (grant.reviewerUserId() != actor || grant.listingId() != listingId) continue;
            if (ownerUserId != null) {
                if (ownerUserId > 0 && ownerUserId.equals(grant.expectedOwnerUserId())) return;
            } else if (brokerId != null && brokerId > 0
                    && brokerId.equals(grant.expectedLegacyBrokerId())) {
                return;
            }
        }
        throw denied();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
