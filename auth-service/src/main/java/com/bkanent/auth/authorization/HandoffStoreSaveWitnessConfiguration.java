package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

@Configuration(proxyBeanMethods=false)
@Profile(HandoffIsolatedAdminSupport.PROFILE)
@ConditionalOnProperty(prefix="handoff.rehearsal",name="store-save-witness-enabled",havingValue="true")
class HandoffStoreSaveWitnessConfiguration {
    @Bean
    ServiceBean<HandoffStoreSaveWitnessRpc> handoffStoreSaveWitness(AuthorizationRepository repo,
            AuthAuthorizationProperties auth,Environment env,ApplicationContext context) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        if (!auth.isEnabled()) throw new IllegalStateException("隔离保存原店核实要求真实 Auth");
        String agentId=env.getRequiredProperty("handoff.rehearsal.store-save-agent-key-id");
        PublicKey agent=ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty("handoff.rehearsal.store-save-agent-public-key"));
        var trusted=auth.getTrustedCallers().get(agentId);
        // 仅同一已验证的受管 Agent 服务；不向其公开通用 Auth 操作，也不借管理员身份。
        if (trusted==null || !"agent-service".equals(trusted.getService()) || !trusted.getAudiences().contains("agent-service")
                || !trusted.getOperations().contains("BIND_EXECUTION")
                || !agent.equals(ServiceIdentityCrypto.decodePublicKey(trusted.getPublicKey())))
            throw new IllegalStateException("隔离保存原店核实缺少确切 Agent 信任根");
        var service=new ServiceBean<HandoffStoreSaveWitnessRpc>(context);
        service.setInterface(HandoffStoreSaveWitnessRpc.class);
        service.setRef(new Recorder(repo,Clock.systemUTC(),agent,auth.getResponseKeyId(),
                ServiceIdentityCrypto.decodePublicKey(auth.getResponsePublicKey()),auth.signingKey()));
        service.setGroup(HandoffStoreSaveWitnessRpc.GROUP);
        service.setVersion(HandoffStoreSaveWitnessRpc.VERSION);
        service.setRegister(false);
        service.setSerialization("fastjson2ctor");
        service.setPreferSerialization("fastjson2ctor");
        return service;
    }

    static final class Recorder implements HandoffStoreSaveWitnessRpc {
        private final AuthorizationRepository repo;
        private final Clock clock;
        private final PublicKey agent;
        private final Map<String,PublicKey> authority;
        private final String keyId;
        private final PrivateKey signer;

        Recorder(AuthorizationRepository repo,Clock clock,PublicKey agent,String keyId,PublicKey auth,PrivateKey signer) {
            this.repo=repo; this.clock=clock; this.agent=agent; this.keyId=keyId;
            this.authority=Map.of(keyId,auth); this.signer=signer;
        }

        @Override public boolean record(Request request) {
            try {
                HandoffStoreSaveWitnessRpc.Proof.verify(request,agent,clock.instant());
                return Boolean.TRUE.equals(repo.withWriterLock(()->recordCurrent(request)));
            } catch (AuthzException | IllegalArgumentException | DataAccessException | TransactionException invalid) {
                return false;
            }
        }

        private boolean recordCurrent(Request request) {
            var now=clock.instant();
            HandoffStoreSaveWitnessRpc.Proof.verify(request,agent,now);
            try (var scope=AuthzRequestScope.verifyAndOpenForwarded(request.authority(),"agent-service",authority,now)) {
                AuthzRequestScope.requireOperation(WRITE);
                AuthzRequestScope.requireOperation(READ_LISTING);
                long owner=AuthzRequestScope.actorId();
                var context=request.authority().context();
                long org=context.orgStoreId(), company=context.companyId();
                var live=repo.snapshot(owner,now).orElseThrow(()->new AuthzException(AuthzErrorCode.PERMISSION_DENIED));
                // 与真实调店共用目录写互斥；先调店或回到同店仍是新版本，不能用本次旧 SAVE 补证。
                if (live.permissionRevision()!=context.permissionRevision() || live.credentialEpoch()!=context.credentialEpoch()
                        || !live.hasPermission(WRITE,now)
                        || !Objects.equals(company,live.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Objects.equals(org,live.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))) return false;
                var at=Timestamp.from(now);
                var rows=repo.jdbc().query("""
                        SELECT m.id,s.revision FROM auth_org_membership m
                        JOIN auth_org_unit s ON s.id=m.org_id AND s.org_type='STORE' AND s.status='ACTIVE' AND s.parent_id=?
                        JOIN auth_work_store_membership_event e ON e.membership_id=m.id AND e.event_slot='OPEN'
                            AND e.user_id=m.user_id AND e.company_id=s.parent_id AND e.store_org_id=s.id
                            AND e.store_business_id=s.store_business_id AND e.store_org_revision=s.revision
                            AND e.valid_from=m.valid_from AND e.event_at<=?
                        WHERE m.user_id=? AND m.org_id=? AND m.is_primary=1 AND m.status='ACTIVE'
                            AND m.valid_from<=? AND (m.valid_until IS NULL OR m.valid_until>?)
                            AND NOT EXISTS (SELECT 1 FROM auth_work_store_membership_event x
                                WHERE x.membership_id=m.id AND x.event_slot='CLOSE')
                            AND NOT EXISTS (SELECT 1 FROM auth_org_membership other
                                JOIN auth_org_unit another ON another.id=other.org_id AND another.org_type='STORE'
                                WHERE other.id<>m.id AND other.user_id=m.user_id AND other.status='ACTIVE'
                                  AND (other.valid_from IS NULL OR other.valid_from<=?) AND (other.valid_until IS NULL OR other.valid_until>?))
                        LIMIT 2
                        """,(r,n)->new Member(r.getLong(1),r.getLong(2)),company,at,owner,org,at,at,at,at);
                if (rows.size()!=1) return false;
                var member=rows.get(0);
                String receipt=request.save().receiptHash(owner), draft=request.save().draftHash();
                var body=HandoffStoreSaveWitnessRpc.Proof.bytes(receipt,draft,owner,company,org,member.id(),member.revision(),
                        context.permissionRevision(),context.credentialEpoch(),keyId);
                var proof=ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(RECORD_DOMAIN,AuthzContract.ALGORITHM,body,signer));
                // 进事务后若已过短票则不落证；不比较跨服务时钟来推断保存与调店先后。
                var end=clock.instant();
                HandoffStoreSaveWitnessRpc.Proof.verify(request,agent,end);
                try (var checked=AuthzRequestScope.verifyAndOpenForwarded(request.authority(),"agent-service",authority,end)) {
                    var prior=repo.jdbc().queryForList("""
                            SELECT proof_signature FROM auth_handoff_store_save_witness WHERE receipt_hash=?
                            """,String.class,receipt);
                    if (!prior.isEmpty()) return prior.equals(java.util.List.of(proof));
                    return repo.jdbc().update("""
                            INSERT INTO auth_handoff_store_save_witness(receipt_hash,draft_hash,actor_user_id,company_id,
                                store_org_id,membership_id,store_revision,permission_revision,credential_epoch,authority_key_id,proof_signature)
                            VALUES(?,?,?,?,?,?,?,?,?,?,?)
                            """,receipt,draft,owner,company,org,member.id(),member.revision(),context.permissionRevision(),
                            context.credentialEpoch(),keyId,proof)==1;
                }
            }
        }
    }
    private record Member(long id,long revision) { }
}
