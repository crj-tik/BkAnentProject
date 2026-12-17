package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
@Profile(HandoffIsolatedAdminSupport.PROFILE)
@ConditionalOnProperty(prefix="handoff.rehearsal",name="administrator-enabled",havingValue="true")
class HandoffIsolatedAdminAuthConfiguration {
    @Bean
    ServiceBean<HandoffIsolatedAdminAuthRpc> handoffIsolatedAdminAuth(AuthorizationRepository repo,AuthAuthorizationProperties auth,
                                                                    ApplicationContext ctx,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        String prefix="handoff.rehearsal.";
        var marketing=new MarketingHandoffFirstView.Key(env.getRequiredProperty(prefix+"marketing-key-id"),
                ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(prefix+"marketing-public-key")));
        var authority=new MarketingHandoffFirstView.Key(auth.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(auth.getResponsePublicKey()));
        var customer=new MarketingHandoffFirstView.Key(env.getRequiredProperty(prefix+"customer-key-id"),
                ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(prefix+"customer-public-key")));
        var trust=new MarketingHandoffFirstView.Trust(marketing,authority,customer);
        var signer=auth.signingKey();
        var allowed=auth.getTrustedCallers().get(marketing.id());
        var op=AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY;
        if (!auth.isEnabled() || allowed==null || !"marketing-content-service".equals(allowed.getService())
                || !allowed.getAudiences().contains("marketing-content-service") || !allowed.getOperations().contains(op.name())
                || !allowed.getPermissionCodes().containsAll(Set.of(MarketingHandoffOperations.ASSIGN,MarketingHandoffOperations.VERIFY_DUTY))
                || !marketing.key().equals(ServiceIdentityCrypto.decodePublicKey(allowed.getPublicKey())))
            throw new IllegalStateException("隔离登记缺少确切营销调用方专项许可");
        final var activation=Instant.parse(env.getRequiredProperty(prefix+"activation"));
        var clock=Clock.systemUTC();
        var authorityKeys=Map.of(authority.id(),authority.key());
        var admission=new MarketingHandoffIdentityAdmission(repo,authorityKeys,Map.of(marketing.id(),marketing.key()),Set.of(op),clock);
        var query=new MarketingHandoffIdentityQuery(repo,clock);
        HandoffIsolatedAdminAuthRpc provider=new HandoffIsolatedAdminAuthRpc() {
            @Override public MarketingHandoffIdentityReceipt duty(Administration r,CallerProof proof) {
                if (r==null || r.command()==null || r.command().action()!=MarketingHandoffIdentityCommand.Action.VERIFY_DUTY) throw denied();
                var event=MarketingHandoffEffectiveMove.dutyEvent(r.command());
                var identity=admission.checkAndIssue(r.command(),r.original(),r.credentialDigest(),r.ingress(),proof,authority.id(),signer);
                try (var ignored=AuthzRequestScope.verifyAndOpenForwarded(r.ingress(),"marketing-content-service",authorityKeys,clock.instant())) {
                    query.requireEffectiveDuty(event,r.command().receiver(),activation);
                    identity.verify(r.command(),r.ingress(),proof,authorityKeys,clock.instant());
                    return identity;
                }
            }
            @Override public MarketingHandoffEffectiveMove.VerifiedAssignment assign(Administration r,CallerProof proof) {
                if (r==null || r.command()==null) throw denied();
                return admission.checkAndIssueForEffectiveMove(r.command(),r.original(),r.credentialDigest(),r.ingress(),proof,authority.id(),signer,activation);
            }
            @Override public MarketingHandoffFirstView.Permit firstView(Administration r,MarketingHandoffFirstView.Offer o) {
                return current(r,o,(now,deadline)->MarketingHandoffFirstView.permit(o,marketing,now,deadline,authority.id(),signer));
            }
            @Override public MarketingHandoffFirstView.Live live(Administration r,MarketingHandoffFirstView.Offer o,
                    MarketingHandoffFirstView.Permit p,UUID challenge) {
                return current(r,o,(now,deadline)->{
                    MarketingHandoffFirstView.verify(o,p,trust,now);
                    if (p.expires()>deadline) throw denied();
                    return MarketingHandoffFirstView.attestAuth(p,challenge,now,authority.id(),signer);
                });
            }
            private <T> T current(Administration r,MarketingHandoffFirstView.Offer offer,BiFunction<Instant,Long,T> work) {
                if (r==null || r.command()==null || r.original()==null || r.ingress()==null) throw denied();
                var location=MarketingHandoffEffectiveMove.locator(r.command());
                return repo.withWriterLock(()->{
                    var now=clock.instant();
                    MarketingHandoffFirstView.verifyOffer(offer,marketing,now);
                    try (var ignored=AuthzRequestScope.verifyAndOpenForwarded(r.ingress(),"marketing-content-service",authorityKeys,now)) {
                        r.command().requireOriginal(r.original(),r.credentialDigest(),r.ingress(),now);
                        var scope=offer.scope();
                        // 首看只借真实指派管理员的本次专项命令，不借审核权限或前端门店参数。
                        if (!offer.adminIngressHash().equals(AuthzCanonicalHash.requestBindingHash(r.original()))
                                || scope.assigner()!=AuthzRequestScope.actorId()
                                || !Long.valueOf(scope.archiveDepartment()).equals(AuthzRequestScope.businessIdentity(AuthzContract.DEPARTMENT_IDENTITY))
                                || scope.assignmentVersion()!=Math.incrementExact(r.command().expectedVersion())
                                || scope.dutyVersion()!=location.dutyVersion() || !scope.authEvent().equals(location.event())
                                || scope.outgoing()!=r.command().outgoing() || scope.receiver()!=r.command().receiver()) throw denied();
                        query.forAssignment(scope.outgoing(),scope.receiver());
                        var facts=repo.snapshot(scope.assigner(),now).orElseThrow(HandoffIsolatedAdminAuthConfiguration::denied);
                        var fact=query.effectiveMove(location.event(),scope.outgoing(),scope.receiver(),activation);
                        if (!Long.valueOf(scope.archiveDepartment()).equals(facts.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY))
                                || fact.company()!=scope.company() || fact.originalStore()!=scope.originalStore()
                                || fact.originalMembership()!=scope.originalMembership() || fact.originalBusinessStore()!=scope.storeBusiness()
                                || fact.originalMappingRevision()!=scope.storeMapping()) throw denied();
                        var fresh=clock.instant();
                        r.command().requireOriginal(r.original(),r.credentialDigest(),r.ingress(),fresh);
                        long deadline=Math.min(r.original().expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(
                                r.ingress().context(),r.ingress().snapshot(),r.ingress().freshness()));
                        return work.apply(fresh,deadline);
                    }
                });
            }
        };
        var service=new ServiceBean<HandoffIsolatedAdminAuthRpc>(ctx);
        service.setInterface(HandoffIsolatedAdminAuthRpc.class);
        service.setRef(provider);
        service.setGroup(HandoffIsolatedAdminAuthRpc.GROUP); service.setVersion(HandoffIsolatedAdminAuthRpc.VERSION);
        service.setRegister(false); service.setSerialization("fastjson2ctor"); service.setPreferSerialization("fastjson2ctor");
        return service;
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
