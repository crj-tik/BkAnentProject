package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Status;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 当前仅为成交首版 MQ：原店只来自真实 STORE 写稿证，不从营销部门及现任职反推。 */
@Component
@ConditionalOnProperty(name="marketing.hr-station-mq.origin-enabled",havingValue="true")
public final class MarketingHrStationMqOrigin {
    private final JdbcTemplate jdbc;
    private final long company;

    @org.springframework.beans.factory.annotation.Autowired
    MarketingHrStationMqOrigin(JdbcTemplate jdbc,Environment env){
        this(jdbc,env.getRequiredProperty("marketing.hr-station-mq.company-id",Long.class));
    }
    MarketingHrStationMqOrigin(JdbcTemplate jdbc,long company){
        this.jdbc=Objects.requireNonNull(jdbc);
        if(company<1)throw new IllegalArgumentException("站内原店证必须配置固定公司");
        this.company=company;
    }
    private record Source(long store,long broker,byte[] digest,String auth) { }

    void recordCase(Attempt a,boolean group,long until){
        if(a==null||a.status()!=Status.PENDING||a.attemptVersion()!=1||a.leaseExpiresAt()!=null||a.recordedAt()!=null
                ||!VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(a.facts().platform())||a.facts().planVersion()!=1)throw conflict();
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))throw unavailable();
        var auth=AuthzRequestScope.requireCurrent();
        var context=auth.context();var f=a.facts();
        if(!Long.valueOf(company).equals(context.companyId())||AuthzRequestScope.actorId()!=f.actorUserId()
                ||!Long.valueOf(f.departmentId()).equals(context.departmentId()))throw conflict();
        long now=Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)",Timestamp.class)).toInstant().getEpochSecond();
        if(until<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
        // original STORE broker 与原组织来自该稿版；实际点击仍按已验部门会话和原终审，始终不移交该权限。
        var proof=source(a,group);
        if(proof.isEmpty())return; // 未接或缺原证的业务可照旧按真实权限入队，但此笔 HR 仍只能待核。
        var o=proof.get();
        String digest=AuthzCanonicalHash.signedResponseHash(auth);
        if(jdbc.update("""
            INSERT INTO marketing_hr_station_mq_origin(attempt_id,receipt_id,task_id,message_id,actor_user_id,
                company_id,original_store_id,original_broker_id,original_department_id,account_id,binding_version,
                draft_id,draft_revision,draft_digest,plan_id,plan_version,snapshot_hash,payload_hash,
                source_kind,source_auth_digest,queue_auth_digest,authorized_until_epoch_s)
              VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,a.attemptId(),a.receiptId(),a.key().taskId(),a.key().messageId(),f.actorUserId(),company,o.store(),o.broker(),
                f.departmentId(),f.accountId(),f.bindingVersion(),f.contentId(),f.contentRevision(),o.digest(),f.planId(),f.planVersion(),
                f.snapshotHash(),f.contentHash(),group?"CASE_GROUP":"CASE_SINGLE",o.auth(),digest,until)!=1)throw conflict();
    }
    private Optional<Source> source(Attempt a,boolean group){
        var f=a.facts();
        String branch=group?"""
            JOIN marketing_trade_image_group_confirmation c ON c.draft_id=v.draft_id AND c.revision=v.revision
                   AND c.actor_user_id=v.actor_user_id AND c.content_digest=v.content_digest
            JOIN marketing_trade_image_group_final_approval p ON p.confirmation_id=c.confirmation_id AND p.owner_user_id=c.actor_user_id
                   AND p.reviewer_user_id<>p.owner_user_id
            WHERE p.decision_id=? AND p.account_id=? AND p.binding_version=? AND c.group_hash=?
            """:"""
            JOIN marketing_case_final_approval p ON p.draft_id=v.draft_id AND p.revision=v.revision
                   AND p.owner_user_id=v.actor_user_id AND p.basis_ref=v.basis_ref AND p.reviewer_user_id<>p.owner_user_id
            JOIN marketing_trade_image_review_packet c ON c.packet_id=p.packet_id AND c.draft_id=v.draft_id
                   AND c.revision=v.revision AND c.actor_user_id=v.actor_user_id
            WHERE p.decision_id=? AND p.account_id=? AND p.binding_version=? AND p.frozen_hash=?
            """;
        var rows=jdbc.query("""
            SELECT o.store_id,o.author_broker_id,o.content_digest,o.auth_digest
             FROM marketing_hr_trade_draft_store_origin o
             JOIN marketing_trade_draft_revision v ON v.draft_id=o.draft_id AND v.revision=o.revision_no
                   AND v.actor_user_id=o.author_user_id AND v.content_digest=o.content_digest
             JOIN marketing_trade_draft d ON d.draft_id=v.draft_id AND d.actor_user_id=v.actor_user_id
                   AND d.current_revision=v.revision AND d.marketing_use='COMPLETED_CASE'
            """+branch+"""
              AND v.marketing_use='COMPLETED_CASE' AND v.source_system='legacy-local'
              AND o.draft_id=? AND o.revision_no=? AND o.author_user_id=? AND o.company_id=? LIMIT 2
            """,(r,n)->new Source(r.getLong(1),r.getLong(2),r.getBytes(3),r.getString(4)),
            f.planId(),f.accountId(),f.bindingVersion(),group?HexFormat.of().parseHex(f.contentHash()):f.contentHash(),f.contentId(),f.contentRevision(),f.actorUserId(),company);
        if(rows.size()>1)throw conflict();
        if(rows.isEmpty())return Optional.empty();
        var s=rows.get(0);
        if(s.store()<1||s.broker()<1||s.digest()==null||s.digest().length!=32||!hash(s.auth()))throw conflict();
        return Optional.of(s);
    }

    public enum State { IN_FLIGHT, QUEUE_OUTCOME_UNKNOWN, ENQUEUED_HISTORY, FAILED_HISTORY }
    /** 内部台账模型不含账号、令牌、正文、图片、外渠标识或可发动作。不能独立授权。 */
    public record Work(String originalMessageKey,String originalReceipt,Instant originalLeaseUntil,
                       Instant originalAuthorizationUntil,long attemptVersion,State status,String versionEvidence) { }

    /** 精确原键只读：调用者仍须独立核本案与实际接收方，不能把一次读当提交、补发或签收。 */
    public Optional<Work> readOriginal(long sameCompany,long originalStore,long originalActor,String originalKey,Instant observed){
        if(sameCompany!=company||originalStore<1||originalActor<1||!uuid(originalKey)||observed==null)throw conflict();
        var rows=jdbc.query("""
            SELECT a.attempt_id,a.receipt_id,a.status,a.attempt_version,a.lease_expires_at,a.recorded_at,
                   o.authorized_until_epoch_s,o.snapshot_hash,o.source_auth_digest,o.queue_auth_digest,o.draft_digest
              FROM marketing_hr_station_mq_origin o
              JOIN marketing_publication_delivery_attempt a ON a.attempt_id=o.attempt_id
                   AND a.receipt_id=o.receipt_id AND a.task_id=o.task_id AND a.message_id=o.message_id
                   AND a.actor_user_id=o.actor_user_id AND a.department_id=o.original_department_id
                   AND a.account_id=o.account_id AND a.binding_version=o.binding_version AND a.plan_id=o.plan_id
                   AND a.plan_version=o.plan_version AND a.snapshot_hash=o.snapshot_hash AND a.content_hash=o.payload_hash
                   AND a.content_id=o.draft_id AND a.content_revision=o.draft_revision AND a.platform='PUBLICATION_MQ'
                   AND a.external_id IS NULL
              JOIN marketing_hr_trade_draft_store_origin s ON s.draft_id=o.draft_id AND s.revision_no=o.draft_revision
                   AND s.author_user_id=o.actor_user_id AND s.company_id=o.company_id AND s.store_id=o.original_store_id
                   AND s.author_broker_id=o.original_broker_id AND s.auth_digest=o.source_auth_digest AND s.content_digest=o.draft_digest
             WHERE o.attempt_id=? AND o.actor_user_id=? AND o.company_id=? AND o.original_store_id=? LIMIT 2
            """,(r,n)->{
                String key=r.getString(1),receipt=r.getString(2),raw=r.getString(3);
                long v=r.getLong(4),until=r.getLong(7);var lease=r.getTimestamp(5);var recorded=r.getTimestamp(6);
                var snapshot=r.getString(8);var provenance=r.getString(9);var auth=r.getString(10);var content=r.getBytes(11);
                if(!uuid(key)||!uuid(receipt)||lease==null||until<=0||!hash(snapshot)||!hash(provenance)||!hash(auth)
                        ||content==null||content.length!=32)throw unavailable();
                var expiry=Instant.ofEpochSecond(until);var actualLease=lease.toInstant();
                var bound=actualLease.isBefore(expiry)?actualLease:expiry;
                State state=switch(raw){
                    case "CLAIMED" -> {if(v!=2||recorded!=null)throw unavailable();
                        yield observed.isBefore(bound)?State.IN_FLIGHT:State.QUEUE_OUTCOME_UNKNOWN;}
                    case "OUTCOME_UNKNOWN","ENQUEUED","FAILED" -> {
                        if(v!=3||recorded==null)throw unavailable();
                        yield "ENQUEUED".equals(raw)?State.ENQUEUED_HISTORY:
                                "FAILED".equals(raw)?State.FAILED_HISTORY:State.QUEUE_OUTCOME_UNKNOWN;
                    }
                    default -> throw unavailable(); // PENDING/意外状态不能看成空、已入队或有权补投。
                };
                var version=HrHandoffCompletionEvidence.digest(String.join("\n","hr-station-mq-original:v1",key,receipt,raw,
                        Long.toString(v),actualLease.toString(),expiry.toString(),snapshot,provenance,auth,HexFormat.of().formatHex(content)));
                return new Work(key,receipt,actualLease,expiry,v,state,version);
            },originalKey,originalActor,sameCompany,originalStore);
        if(rows.size()>1)throw conflict();
        return rows.stream().findFirst();
    }
    private static boolean uuid(String x){return x!=null&&x.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");}
    private static boolean hash(String x){return x!=null&&x.matches("[a-f0-9]{64}");}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
