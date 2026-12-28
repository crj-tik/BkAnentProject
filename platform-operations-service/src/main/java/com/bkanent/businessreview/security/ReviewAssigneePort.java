package com.bkanent.businessreview.security;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 负责人名单与独立短期提交校验；禁止使用浏览器给出的用户 id 作为授权依据。 */
public interface ReviewAssigneePort {
    record Member(long actorId,String displayName){}
    List<Member> candidates(TrustedStoreScopePort.StoreScope scope,String operation);
    long requireMembersUntil(TrustedStoreScopePort.StoreScope scope,String operation,Set<Long> members);
    default void requireMembers(TrustedStoreScopePort.StoreScope scope,String operation,Set<Long> members){
        requireLive(requireMembersUntil(scope,operation,members));
    }
    static void requireLive(long deadline){
        if(Instant.now().getEpochSecond()>=deadline)throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
}
