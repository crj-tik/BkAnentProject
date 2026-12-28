package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** 新经营月报的唯一可信身份范围；原业绩店与当下授权店独立，排行不授客户、交易明细权限。 */
public final class SalesReportScopeAdmission {
    private final AuthorizationRepository repository;
    private final Map<String,PublicKey> authorityKeys,platformKeys;
    private final Clock clock;
    public SalesReportScopeAdmission(AuthorizationRepository repository,Map<String,PublicKey> authorityKeys,
            Map<String,PublicKey> platformKeys,Clock clock){
        this.repository=repository;this.authorityKeys=Map.copyOf(authorityKeys);this.platformKeys=Map.copyOf(platformKeys);this.clock=clock;
    }

    public SalesReportScopeReceipt verify(SalesReportScopeReceipt.Target target,RequestBinding original,String credentialDigest,
            AuthzResponse ingress,CallerProof proof,String keyId,PrivateKey key){
        if(target==null||original==null||credentialDigest==null||ingress==null||proof==null)throw denied();
        Instant now=clock.instant();
        AuthzSignature.verifyCallerProof(proof,SalesReportScopeReceipt.CALLER,"auth-service",SalesReportScopeReceipt.RPC,
                proof.requestId(),SalesReportScopeReceipt.callerHash(target,ingress,original),proof.nonce(),
                Set.of(SalesReportScopeReceipt.RPC),platformKeys,now);
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(ingress,SalesReportScopeReceipt.CALLER,authorityKeys,now)){
            SalesReportScopeReceipt.requireOriginal(target,ingress,original,credentialDigest,now);
            AuthzRequestScope.requireOperation(target.operation());
            var context=ingress.context();
            long actor=AuthzRequestScope.actorId();
            if(proof.requestId().equals(original.requestId())||proof.nonce().equals(original.nonce())
                    ||proof.issuedAtEpochSecond()<context.issuedAtEpochSecond()
                    ||proof.expiresAtEpochSecond()>Math.min(original.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(context,ingress.snapshot(),ingress.freshness())))throw denied();
            if(!repository.consumeNonce(SalesReportScopeReceipt.CALLER,proof.keyId(),AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)),now,Instant.ofEpochSecond(proof.expiresAtEpochSecond())))
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            return repository.withWriterLock(()->{
                var at=clock.instant();
                if(!repository.roleOnlyMode())throw denied();
                var current=repository.snapshot(actor,at).orElseThrow(SalesReportScopeAdmission::denied);
                Long company=current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY);
                if(!"ACTIVE".equals(current.status())||current.permissionRevision()!=context.permissionRevision()
                        ||current.credentialEpoch()!=context.credentialEpoch()||!current.permissions().contains(target.operation())
                        ||company==null||company<=0||!company.equals(context.businessIdentities().get(AuthzContract.COMPANY_IDENTITY)))throw denied();
                Long broker=null,storeOrg=null,storeBusiness=null;
                long deadline=at.plusSeconds(5).getEpochSecond();
                if(current.grantDeadline()!=null)deadline=Math.min(deadline,current.grantDeadline().getEpochSecond());
                // 公司权限不从管理员名称或门店权限扩大；本人/本店均须当前真实唯一主门店。
                if(target.scope()!=SalesReportScopeReceipt.Scope.COMPANY){
                    storeOrg=current.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
                    storeBusiness=current.businessIdentities().get("STORE");
                    if(storeOrg==null||storeOrg<=0||storeBusiness==null||storeBusiness<=0
                            ||!storeOrg.equals(context.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                            ||!storeBusiness.equals(context.businessIdentities().get("STORE"))
                            ||!repository.hasUniqueCurrentStore(actor,company,storeOrg,at))throw denied();
                }
                if(target.scope()==SalesReportScopeReceipt.Scope.PERSONAL){
                    broker=current.businessIdentities().get("BROKER");
                    if(broker==null||broker<=0||!broker.equals(context.businessIdentities().get("BROKER")))throw denied();
                }
                List<SalesReportScopeReceipt.Member> members=List.of();
                if(target.scope()==SalesReportScopeReceipt.Scope.RANKING_STORE){
                    var roster=roster(company,storeOrg,storeBusiness,at);
                    members=roster.members();deadline=Math.min(deadline,roster.deadline());
                    if(members.stream().noneMatch(m->m.userId()==actor))throw denied();
                }
                return SalesReportScopeReceipt.issue(target,ingress,original,proof,actor,company,broker,storeOrg,storeBusiness,members,
                        current.permissionRevision(),current.credentialEpoch(),clock.instant(),deadline,keyId,key);
            });
        }
    }
    private record Candidate(long user,String name,String accountStatus,Integer deleted,String authorizationStatus){}
    private record Roster(List<SalesReportScopeReceipt.Member> members,long deadline){}
    private Roster roster(long company,long org,long business,Instant now){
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
        var members=new ArrayList<SalesReportScopeReceipt.Member>();
        long deadline=now.plusSeconds(5).getEpochSecond(),prior=0;
        for(var c:candidates){
            if(c.user()<=prior||c.accountStatus()==null||c.deleted()==null)throw unavailable();
            prior=c.user();
            if(c.deleted()!=0||!"ACTIVE".equals(c.accountStatus()))continue;
            if(c.authorizationStatus()==null)throw unavailable();
            if(!"ACTIVE".equals(c.authorizationStatus()))continue;
            var member=repository.snapshot(c.user(),now).orElseThrow(SalesReportScopeAdmission::unavailable);
            if(!"ACTIVE".equals(member.status())||!Long.valueOf(company).equals(member.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    ||!Long.valueOf(org).equals(member.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                    ||!Long.valueOf(business).equals(member.businessIdentities().get("STORE"))
                    ||!repository.hasUniqueCurrentStore(c.user(),company,org,now)||c.name()==null||c.name().isBlank())throw unavailable();
            if(member.grantDeadline()!=null)deadline=Math.min(deadline,member.grantDeadline().getEpochSecond());
            // 不猜业务身份：非经纪岗位仍属于当前名单，但其空经纪编号不能凭空形成排行贡献。
            members.add(new SalesReportScopeReceipt.Member(c.user(),member.businessIdentities().get("BROKER"),c.name()));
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
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
