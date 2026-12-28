package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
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
                    var roster=CurrentStoreMemberRoster.read(repository,company,storeOrg,storeBusiness,at);
                    members=roster.members().stream().map(m->new SalesReportScopeReceipt.Member(m.userId(),m.brokerId(),m.displayName())).toList();deadline=Math.min(deadline,roster.deadline());
                    if(members.stream().noneMatch(m->m.userId()==actor))throw denied();
                }
                return SalesReportScopeReceipt.issue(target,ingress,original,proof,actor,company,broker,storeOrg,storeBusiness,members,
                        current.permissionRevision(),current.credentialEpoch(),clock.instant(),deadline,keyId,key);
            });
        }
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
