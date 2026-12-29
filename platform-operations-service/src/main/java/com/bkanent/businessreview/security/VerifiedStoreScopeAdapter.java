package com.bkanent.businessreview.security;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzContract;
import org.springframework.stereotype.Component;
import java.util.Set;

/** Uses the Auth-signed STORE identity as the only trusted store scope. */
@Component
public class VerifiedStoreScopeAdapter implements TrustedStoreScopePort {
    @Override
    public StoreScope requireStore(Long requestedStoreId, String operation) {
        if(ScopedReviewExecutionScope.active())return ScopedReviewExecutionScope.store(requestedStoreId,operation);

        VerifiedDomainAuthorization.requireOperation(operation);
        VerifiedDomainAuthorization.VerifiedContext verified = VerifiedDomainAuthorization.requireVerifiedContext();
        AuthorizationContext context = verified.context();
        if (!"platform-operations-service".equals(context.audience()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        Long signedStoreId = context.businessIdentities().get("STORE");
        Long companyId=context.businessIdentities().get(AuthzContract.COMPANY_IDENTITY);
        Long storeOrgId=context.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
        if (signedStoreId == null || signedStoreId<=0 || companyId==null || companyId<=0 || storeOrgId==null || storeOrgId<=0
                || (requestedStoreId != null && !signedStoreId.equals(requestedStoreId)))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return new StoreScope(Long.parseLong(context.actorId()), signedStoreId,
                context.allowedOperations().stream().filter(VerifiedDomainAuthorization::hasOperation).collect(java.util.stream.Collectors.toUnmodifiableSet()),
                context.permissionRevision(),companyId,storeOrgId);
    }
}
