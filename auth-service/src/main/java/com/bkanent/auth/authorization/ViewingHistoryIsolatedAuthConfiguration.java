package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile(ViewingHistoryReviewProof.PROFILE)
@ConditionalOnProperty(prefix="customer.viewing-history.rehearsal", name="enabled", havingValue="true")
public class ViewingHistoryIsolatedAuthConfiguration {
    private static final AuthzRpcOperation OP = AuthzRpcOperation.CHECK_CUSTOMER_VIEWING_HISTORY;
    @Bean
    ServiceBean<ViewingHistoryReviewProof.Rpc> historicalViewingAuth(AuthorizationRepository repository,
            AuthAuthorizationProperties auth, Environment env, ApplicationContext context) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        String prop = "customer.viewing-history.rehearsal.";
        String id = env.getRequiredProperty(prop+"caller-key-id");
        long appointed = env.getRequiredProperty(prop+"reviewer-user-id",Long.class);
        long appointedStore = env.getRequiredProperty(prop+"reviewer-store-org-id",Long.class);
        boolean anomaly=env.getProperty(prop+"anomaly-read-enabled",Boolean.class,false);
        long anomalyManager=anomaly?env.getRequiredProperty(prop+"anomaly-manager-user-id",Long.class):0;
        long anomalyStore=anomaly?env.getRequiredProperty(prop+"anomaly-manager-store-org-id",Long.class):0;
        var ops=anomaly?Set.of(OP.name(),AuthzRpcOperation.CHECK_CUSTOMER_VIEWING_ANOMALY.name()):Set.of(OP.name());
        var record = auth.getTrustedCallers().get(id);
        if (!auth.isEnabled() || appointed<=0 || appointedStore<=0 || record==null
                || !ViewingHistoryReviewProof.APP.equals(record.getService())
                || !record.getAudiences().contains(ViewingHistoryReviewProof.APP)
                || !Set.copyOf(record.getOperations()).equals(ops)
                || (anomaly && (anomalyManager<=0 || anomalyStore<=0 || !record.getPermissionCodes().contains(ViewingHistoryReviewProof.ANOMALY_READ)))
                || !record.getPermissionCodes().containsAll(Set.of(ViewingHistoryReviewProof.SUBMIT,ViewingHistoryReviewProof.REVIEW)))
            throw new IllegalStateException("隔离历史实看缺少专用调用名单或明确在岗审核人");
        var authority = ServiceIdentityCrypto.decodePublicKey(auth.getResponsePublicKey());
        var caller = ServiceIdentityCrypto.decodePublicKey(record.getPublicKey());
        if (authority.equals(caller)) throw new IllegalStateException("隔离申请方密钥不得是 Auth 签发密钥");
        var sut = new Provider(repository,Clock.systemUTC(),appointed,appointedStore,Map.of(id,caller),
                auth.getResponseKeyId(),authority,auth.signingKey(),anomalyManager,anomalyStore);
        var svc = new ServiceBean<ViewingHistoryReviewProof.Rpc>(context);
        svc.setInterface(ViewingHistoryReviewProof.Rpc.class); svc.setRef(sut);
        svc.setGroup(ViewingHistoryReviewProof.GROUP); svc.setVersion("1.0"); svc.setRegister(false);
        svc.setSerialization("fastjson2ctor"); svc.setPreferSerialization("fastjson2ctor");
        return svc;
    }

    // 正式能力复用同一份发生日证据；只按角色权限和当前唯一门店决定审核人。
    public static ViewingHistoryReviewProof.Receipt checkCurrent(AuthorizationRepository repository,Clock clock,
            Map<String,PublicKey> callerKeys,String authorityId,PublicKey authority,PrivateKey signingKey,
            ViewingHistoryReviewProof.Request request,CallerProof proof) {
        if(!repository.roleOnlyMode()) throw denied(); // 仅接受现行纯角色授权。
        return new Provider(repository,clock,0,0,callerKeys,authorityId,authority,signingKey).verify(request,proof);
    }

    static final class Provider implements ViewingHistoryReviewProof.Rpc {
        private final AuthorizationRepository repo;
        private final Clock clock;
        private final long reviewer, reviewerStore, anomalyManager, anomalyStore;
        private final Map<String,PublicKey> callerKeys, authorityKeys;
        private final String keyId;
        private final PrivateKey key;
        Provider(AuthorizationRepository repo,Clock clock,long reviewer,long reviewerStore,Map<String,PublicKey> callerKeys,
                 String keyId,PublicKey authority,PrivateKey key) {
            this(repo,clock,reviewer,reviewerStore,callerKeys,keyId,authority,key,0,0);
        }
        Provider(AuthorizationRepository repo,Clock clock,long reviewer,long reviewerStore,Map<String,PublicKey> callerKeys,
                 String keyId,PublicKey authority,PrivateKey key,long anomalyManager,long anomalyStore) {
            this.repo=repo; this.clock=clock; this.reviewer=reviewer; this.reviewerStore=reviewerStore;
            this.anomalyManager=anomalyManager; this.anomalyStore=anomalyStore;
            this.callerKeys=Map.copyOf(callerKeys); this.keyId=keyId; this.key=key; authorityKeys=Map.of(keyId,authority);
        }
        @Override public ViewingHistoryReviewProof.Receipt verify(ViewingHistoryReviewProof.Request req, CallerProof caller) {
            if(req==null || caller==null) throw denied();
            var now=clock.instant();
            var original=req.original();
            var c=req.ingress().context();
            boolean anomaly=req.target().anomaly();
            if(anomaly && reviewer>0 && (anomalyManager<=0 || anomalyStore<=0)) throw denied();
            var op=req.target().rpcOperation();
            AuthzSignature.verifyCallerProof(caller, ViewingHistoryReviewProof.APP,"auth-service",op,
                    caller.requestId(),req.hash(),caller.nonce(),Set.of(op),callerKeys,now);
            try(var ignored=AuthzRequestScope.verifyAndOpenForwarded(req.ingress(),ViewingHistoryReviewProof.APP,authorityKeys,now)) {
                req.requireOriginal(now);
                var target=req.target();
                long actor=AuthzRequestScope.actorId();
                Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
                if(company==null || company<=0 || caller.requestId().equals(original.requestId())
                        || caller.nonce().equals(original.nonce()) || caller.issuedAtEpochSecond()<c.issuedAtEpochSecond()
                        || caller.expiresAtEpochSecond()>Math.min(original.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(
                            c,req.ingress().snapshot(),req.ingress().freshness()))) throw denied();
                if (!repo.consumeNonce(ViewingHistoryReviewProof.APP,caller.keyId(),AuthzCanonicalHash.bodyHash(
                        caller.nonce().getBytes(StandardCharsets.US_ASCII)),now,Instant.ofEpochSecond(caller.expiresAtEpochSecond())))
                    throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
                return repo.withWriterLock(()-> {
                    var at=clock.instant();
                    req.requireOriginal(at);
                    if(reviewer==0 && !repo.roleOnlyMode())throw denied();
                    var operator=repo.snapshot(actor,at).orElseThrow(ViewingHistoryIsolatedAuthConfiguration::denied);
                    var duty=new WorkStoreDayAttribution(repo);
                    if(anomaly && reviewer>0 && !target.queue()) {
                        // 只准获专权的指定经理读本店发生日异常，不能用经纪人现店回推历史归属。
                        if(actor!=anomalyManager || actor==target.brokerActor() || operator.businessAdmin()
                                || !"ACTIVE".equals(operator.status()) || !operator.permissions().contains(target.operation())
                                || operator.permissionRevision()!=c.permissionRevision() || operator.credentialEpoch()!=c.credentialEpoch()
                                || !company.equals(operator.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))) throw denied();
                        var active=duty.read(actor,company,at,at).current();
                        if(!matches(operator,active) || active.organization()!=anomalyStore) throw denied();
                        long ms=target.occurrences().get(0);
                        var occurred=Instant.ofEpochMilli(ms);
                        requireHistoricalBroker(company,target.brokerActor(),target.brokerId(),occurred);
                        var origin=duty.readRecordedViewing(target.brokerActor(),company,occurred,at);
                        if(origin.attributed().organization()!=anomalyStore) throw denied();
                        return ViewingHistoryReviewProof.Receipt.issue(req,caller,actor,company,active.organization(),
                                java.util.List.of(new ViewingHistoryReviewProof.Day(ms,origin.attributed(),origin.workingAtOccurrence())),
                                clock.instant(),keyId,key);
                    }
                    if(target.queue()) {
                        if(anomaly && reviewer>0) throw denied(); // 隔离旧能力不放大为列表。
                        // 仅供本次 Customer 待审查询，绝不返回全公司人员或生成代办票。
                        if(!"ACTIVE".equals(operator.status()) || operator.permissionRevision()!=c.permissionRevision()
                                || operator.credentialEpoch()!=c.credentialEpoch() || !operator.permissions().contains(target.operation())
                                || !company.equals(operator.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))) throw denied();
                        var store=duty.read(actor,company,at,at).current();
                        if(!matches(operator,store) || (reviewer>0 && (actor!=reviewer || store.organization()!=reviewerStore))) throw denied();
                        var ids=repo.jdbc().queryForList("""
                            SELECT DISTINCT user_id FROM auth_org_membership WHERE org_id=? AND is_primary=1 AND status='ACTIVE'
                              AND (valid_from IS NULL OR valid_from<=?) AND (valid_until IS NULL OR valid_until>?)
                            ORDER BY user_id
                            """,Long.class,store.organization(),Timestamp.from(at),Timestamp.from(at));
                        var brokers=new ArrayList<ViewingHistoryReviewProof.BrokerRef>();
                        for(long user:ids) {
                            if(user==actor) continue;
                            var member=repo.snapshot(user,at).orElse(null);
                            if(member==null || !"ACTIVE".equals(member.status()) || !company.equals(member.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                                    || !matches(member,store) || !repo.hasUniqueCurrentStore(user,company,store.organization(),at)) continue;
                            Long business=member.businessIdentities().get("BROKER");
                            if(business!=null && business>0) brokers.add(new ViewingHistoryReviewProof.BrokerRef(user,business));
                        }
                        return ViewingHistoryReviewProof.Receipt.issue(req,caller,actor,company,store.organization(),
                                java.util.List.of(),brokers,clock.instant(),keyId,key);
                    }
                    var broker=repo.snapshot(target.brokerActor(),at).orElseThrow(ViewingHistoryIsolatedAuthConfiguration::denied);
                    if(!"ACTIVE".equals(operator.status()) || !"ACTIVE".equals(broker.status())
                            || operator.permissionRevision()!=c.permissionRevision() || operator.credentialEpoch()!=c.credentialEpoch()
                            || !operator.permissions().contains(target.operation())
                            || !company.equals(operator.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                            || !company.equals(broker.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                            || !Long.valueOf(target.brokerId()).equals(broker.businessIdentities().get("BROKER"))) throw denied();
                    var operatorStore=duty.read(actor,company,at,at).current();
                    var brokerStore=duty.read(target.brokerActor(),company,at,at).current();
                    if(!matches(operator,operatorStore) || !matches(broker,brokerStore)
                            || operatorStore.organization()!=brokerStore.organization()) throw denied();
                    if (target.phase()==ViewingHistoryReviewProof.Phase.SUBMIT) {
                        if(actor!=target.brokerActor()) throw denied();
                    } else if(actor==target.brokerActor() || (reviewer>0
                            && (actor!=reviewer || operatorStore.organization()!=reviewerStore || operator.businessAdmin()))) throw denied();
                    var exact = new ArrayList<ViewingHistoryReviewProof.Day>();
                    for(long ms:target.occurrences()) {
                        var occurrence=Instant.ofEpochMilli(ms);
                        requireHistoricalBroker(company,target.brokerActor(),target.brokerId(),occurrence);
                        var originalDay=anomaly ? duty.readRecordedViewing(target.brokerActor(),company,occurrence,at)
                                : duty.readHistorical(target.brokerActor(),company,occurrence,at);
                        exact.add(new ViewingHistoryReviewProof.Day(ms,originalDay.attributed(),originalDay.workingAtOccurrence()));
                    }
                    return ViewingHistoryReviewProof.Receipt.issue(req,caller,actor,company,brokerStore.organization(),
                            exact,clock.instant(),keyId,key);
                });
            }
        }
        private static boolean matches(EffectivePermissionService.Snapshot actor,ListingRegistrationDayStoreReceipt.Store store) {
            return Long.valueOf(store.organization()).equals(actor.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                    && Long.valueOf(store.business()).equals(actor.businessIdentities().get("STORE"));
        }
        private void requireHistoricalBroker(long company,long actor,long broker,Instant occurrence) {
            // 只取该日该时刻前的真实 Auth 编号变动，不以当前编号替旧编号。
            var rows=repo.jdbc().query("""
                SELECT h.subject_company_id,h.broker_after,
                  EXISTS(SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=h.event_id
                      AND a.actor_id=h.operator_user_id AND a.actor_revision=h.operator_revision
                      AND a.action='BROKER_IDENTITY_ASSIGNED' AND a.target_type='BROKER' AND a.target_id=h.broker_after) AS audited
                FROM auth_broker_identity_history h WHERE h.subject_user_id=? AND h.effective_at<=?
                ORDER BY h.effective_at DESC,h.revision_after DESC LIMIT 1
                """,(rs,n)->new BrokerFact(rs.getObject(1,Long.class),rs.getObject(2,Long.class),rs.getBoolean(3)),
                    actor,Timestamp.from(occurrence));
            if(rows.size()!=1 || !rows.get(0).audited() || !Long.valueOf(broker).equals(rows.get(0).broker())
                    || !Long.valueOf(company).equals(rows.get(0).company())) throw denied();
        }
        private record BrokerFact(Long company,Long broker,boolean audited) { }
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
