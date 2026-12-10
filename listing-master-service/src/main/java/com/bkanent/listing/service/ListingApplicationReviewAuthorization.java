package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.listing.config.ListingApplicationReviewScopeProperties;
import org.springframework.stereotype.Component;

/** 精确操作及服务端房源范围分别校验，普通专项审核须按逐房配置显式启用，不能由 .all 或同店推断。 */
@Component
public class ListingApplicationReviewAuthorization {
    public static final String OPERATION = "listing.application.review";

    private final ListingApplicationReviewScopeProperties properties;

    public ListingApplicationReviewAuthorization(ListingApplicationReviewScopeProperties properties) {
        this.properties = properties;
    }

    /** Preflight before looking up a resource; it does not authorize a decision or a read. */
    boolean mayAttempt(long listingId) {
        if (!AuthzRequestScope.hasOperation(OPERATION)) return false;
        if (AuthzRequestScope.businessAdmin()) return true;
        long actor = AuthzRequestScope.actorId();
        return properties.getGrants().stream().anyMatch(g -> g.delegated()
                && g.reviewerUserId() == actor && g.listingId() == listingId);
    }

    Long queueCompany() {
        if (!AuthzRequestScope.hasOperation(OPERATION)) return null;
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        return company != null && properties.getQueueCompanyIds().contains(company) ? company : null;
    }

    long requireQueueCompany() {
        Long company = queueCompany();
        if (company == null) throw denied();
        return company;
    }

    void requireAttempt(long listingId) {
        AuthzRequestScope.requireOperation(OPERATION);
        if (!mayAttempt(listingId) && queueCompany() == null) throw denied();
    }

    public void require(long listingId, Long ownerUserId, Long brokerId) {
        AuthzRequestScope.requireOperation(OPERATION);
        if (listingId <= 0) throw denied();
        boolean admin = AuthzRequestScope.businessAdmin();
        long actor = AuthzRequestScope.actorId();
        // 每次调用重新读取当前服务端不可变范围快照；批准事务中还需以锁内当前归属再次调用。
        for (var grant : properties.getGrants()) {
            if (grant.reviewerUserId() != actor || grant.listingId() != listingId) continue;
            if (!admin && (!grant.delegated() || ownerUserId == null || ownerUserId == actor)) continue;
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
