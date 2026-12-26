package com.bkanent.common.authz;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;

/** All three components require signature/time verification before the caller may use them. */
@com.alibaba.fastjson2.annotation.JSONType(serializeFilters=AuthzResponse.OmitAbsentHrPolicy.class)
public record AuthzResponse(AuthorizationSnapshot snapshot, AuthorizationContext context,
                            AuthzFreshness freshness,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                            HrRolePolicyEvidence hrRolePolicy) implements Serializable {
    @Serial private static final long serialVersionUID = 1L;

    public AuthzResponse(AuthorizationSnapshot snapshot,AuthorizationContext context,AuthzFreshness freshness){
        this(snapshot,context,freshness,null);
    }

    public AuthzResponse {
        AuthzContract.require(snapshot != null && context != null && freshness != null);
        AuthzContract.check(snapshot.actorId().equals(context.actorId())
                && snapshot.actorId().equals(freshness.userId())
                && snapshot.permissionRevision() == context.permissionRevision()
                && snapshot.permissionRevision() == freshness.permissionRevision()
                && snapshot.businessIdentities().equals(context.businessIdentities())
                && context.credentialEpoch() == freshness.credentialEpoch()
                && context.permissionHash().equals(AuthzCanonicalHash.snapshotHash(snapshot))
                && context.permissionHash().equals(freshness.permissionHash())
                && snapshot.permissions().containsAll(
                        AuthzOperationPolicy.requiredPermissions(context.allowedOperations())),
                AuthzErrorCode.CONTEXT_CONFLICT);
        AuthzContract.check(freshness.status() == AuthorizationStatus.ACTIVE, AuthzErrorCode.AUTHENTICATION_FAILED);
        AuthzContract.check(snapshot.grantDeadlineEpochSecond() == null
                || context.expiresAtEpochSecond() <= snapshot.grantDeadlineEpochSecond(), AuthzErrorCode.CONTEXT_CONFLICT);
        AuthzContract.check(Objects.equals(context.algorithm(), freshness.algorithm()), AuthzErrorCode.CONTEXT_CONFLICT);
    }

    /** 本 DTO 的旧 RPC 写入器默认写 null；只省略新增的可选空事实，旧其它 null 字段仍原样。 */
    public static final class OmitAbsentHrPolicy implements com.alibaba.fastjson2.filter.PropertyFilter {
        @Override public boolean apply(Object object,String name,Object value){
            return !("hrRolePolicy".equals(name)&&value==null);
        }
    }

    @Override public String toString() { return "AuthzResponse[REDACTED]"; }
}
