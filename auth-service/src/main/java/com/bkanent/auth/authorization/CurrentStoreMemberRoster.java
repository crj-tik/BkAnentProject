package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** 同一真实当前主门店名单，只由 Auth 内部获准的精确用途调用。 */
final class CurrentStoreMemberRoster {
    private CurrentStoreMemberRoster(){}
    record Member(long userId,Long brokerId,String displayName,Set<String> permissions){
        Member {permissions=Set.copyOf(permissions);}
    }
    private record Candidate(long user,String name,String accountStatus,Integer deleted,String authorizationStatus){}
    record Roster(List<Member> members,long deadline){}
    static Roster read(AuthorizationRepository repository,long company,long org,long business,Instant now){
        var at=Timestamp.from(now);
        // 枚举所有当前店主成员而非只查有交易的人。完整名单中同名人员以稳定UCID独立保留。
        var candidates=repository.jdbc().query("""
                SELECT m.user_id,u.display_name,u.account_status,u.deleted,s.status AS authorization_status
                FROM auth_org_membership m LEFT JOIN user_account u ON u.id=m.user_id
                LEFT JOIN auth_user_authorization_state s ON s.user_id=m.user_id
                WHERE m.org_id=? AND m.is_primary=1 AND m.status='ACTIVE'
                AND (m.valid_from IS NULL OR m.valid_from<=?) AND (m.valid_until IS NULL OR m.valid_until>?)
                ORDER BY m.user_id
                """,(r,n)->new Candidate(r.getLong(1),r.getString(2),r.getString(3),r.getObject(4,Integer.class),r.getString(5)),org,at,at);
        var members=new ArrayList<Member>();
        long deadline=now.plusSeconds(5).getEpochSecond(),prior=0;
        for(var c:candidates){
            if(c.user()<=prior||c.accountStatus()==null||c.deleted()==null)throw unavailable();
            prior=c.user();
            if(c.deleted()!=0||!"ACTIVE".equals(c.accountStatus()))continue;
            if(c.authorizationStatus()==null)throw unavailable();
            if(!"ACTIVE".equals(c.authorizationStatus()))continue;
            var member=repository.snapshot(c.user(),now).orElseThrow(CurrentStoreMemberRoster::unavailable);
            if(!"ACTIVE".equals(member.status())||!Long.valueOf(company).equals(member.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    ||!Long.valueOf(org).equals(member.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                    ||!Long.valueOf(business).equals(member.businessIdentities().get("STORE"))
                    ||!repository.hasUniqueCurrentStore(c.user(),company,org,now)||c.name()==null||c.name().isBlank())throw unavailable();
            if(member.grantDeadline()!=null)deadline=Math.min(deadline,member.grantDeadline().getEpochSecond());
            // 不猜业务身份：非经纪岗位仍属于当前名单，但其空经纪编号不能凭空形成排行贡献。
            members.add(new Member(c.user(),member.businessIdentities().get("BROKER"),c.name(),Set.copyOf(member.permissions())));
        }
        // 当前名单未含未来新进人员；下一次有效成员起止边界也必须较短，避免短票跨边界。
        var future=repository.jdbc().queryForObject("""
                SELECT MIN(CASE WHEN valid_from>? THEN valid_from ELSE valid_until END)
                FROM auth_org_membership WHERE org_id=? AND status='ACTIVE' AND is_primary=1
                AND (valid_until IS NULL OR valid_until>?)
                AND (valid_from IS NULL OR valid_until IS NULL OR valid_from<valid_until)
                """,Timestamp.class,at,org,at);
        if(future!=null)deadline=Math.min(deadline,future.toInstant().getEpochSecond());
        return new Roster(List.copyOf(members),deadline);
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
