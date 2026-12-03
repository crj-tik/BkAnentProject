package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingDelistScopeProperties;
import org.springframework.stereotype.Component;

/** 下架有负责人和逐房授权管理员两种资格。读取详情、审核及其他命令独立鉴权。 */
@Component
public class ListingDelistAuthorization {
    public static final String ADMIN_OPERATION = "listing.delist.admin";
    private static final String OWNER_OPERATION = "listing.status.update.own";

    private final ListingDelistScopeProperties scope;

    public ListingDelistAuthorization(ListingDelistScopeProperties scope) {
        this.scope = scope;
    }

    public void requireCandidate(long listingId) {
        if (AuthzRequestScope.hasOperation(OWNER_OPERATION)) return;
        requireAdministrator();
        long actor = AuthzRequestScope.actorId();
        if (scope.getGrants().stream().noneMatch(grant ->
                grant.administratorUserId() == actor && grant.listingId() == listingId)) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    public void require(long listingId, Long ownerUserId, Long brokerId) {
        if (AuthzRequestScope.hasOperation(OWNER_OPERATION)) {
            try {
                AuthzRequestScope.requireUserOrLegacyBrokerOwnership(ownerUserId, brokerId, OWNER_OPERATION, null);
                return;
            } catch (AuthzException denied) {
                if (denied.code() != AuthzErrorCode.PERMISSION_DENIED) throw denied;
                // 有负责人操作码的管理员也可能通过独立的逐房授权办理非本人房源。
            }
        }
        requireAdministrator();
        long actor = AuthzRequestScope.actorId();
        if (scope.getGrants().stream().noneMatch(grant -> grant.matches(actor, listingId, ownerUserId, brokerId))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    private static void requireAdministrator() {
        AuthzRequestScope.requireOperation(ADMIN_OPERATION);
        if (!AuthzRequestScope.businessAdmin()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }
}
