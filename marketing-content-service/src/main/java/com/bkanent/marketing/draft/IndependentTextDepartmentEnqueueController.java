package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static com.bkanent.marketing.draft.IndependentTextDepartmentApplicationController.actor;
import static com.bkanent.marketing.draft.IndependentTextDepartmentApplicationController.requireConfirmation;
import static com.bkanent.marketing.draft.IndependentTextDepartmentApplicationController.uuid;

/** 本人独立确认一次内部入队，默认关闭；没有外部账号、消费或重投入口。 */
@RestController
@ConditionalOnProperty(prefix="marketing.independent-text-department-enqueue-v1", name="enabled", havingValue="true")
public class IndependentTextDepartmentEnqueueController {
    static final String ROOT="/marketing/drafts/independent-text/v1/department-applications/";
    static final String PATH=ROOT+"{applicationId}/queue-confirmations/{commandId}";
    static final String OPERATION="marketing.campaign.publish";
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(IndependentTextDepartmentEnqueueController.class);
    private static final long CLAIM_MS=12_000;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate outsideTx;
    private final Transport transport;
    private final Clock clock;

    @Autowired
    public IndependentTextDepartmentEnqueueController(JdbcTemplate jdbc,PlatformTransactionManager manager,Transport transport) {
        this(jdbc,manager,transport,Clock.systemUTC());
    }

    IndependentTextDepartmentEnqueueController(JdbcTemplate jdbc,PlatformTransactionManager manager,Transport transport,Clock clock) {
        this.jdbc=jdbc; this.clock=clock; this.transport=transport;
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outsideTx=new TransactionTemplate(manager);
        outsideTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        if (!validTopic(transport.topic())) throw new IllegalArgumentException("Invalid internal publication topic");
    }

    @PutMapping(path=PATH, consumes="application/json")
    public ResponseEntity<ApiResponse<Receipt>> confirm(@PathVariable(name="applicationId") String applicationId,
            @PathVariable(name="commandId") String commandId,@RequestBody byte[] body) {
        String id=uuid(applicationId), command=uuid(commandId), path=ROOT+id+"/queue-confirmations/"+command;
        var caller=actor(path,body);
        requireConfirmation(body);
        // 独立事务先提交不可再领的认领。同键读历史，异键或改体不得再发送。
        var admission=Objects.requireNonNull(tx.execute(state->admit(id,command,caller)));
        var persisted=admission.attempt();
        Receipt receipt=persisted.receipt();
        if (admission.fresh()) {
            try {
                var message=Objects.requireNonNull(tx.execute(state->verifyForSend(id,caller,persisted)));
                // 确切现权与原绑定检查的事务已释放，网络调用不持任何本库锁。
                var dispatch=Objects.requireNonNull(outsideTx.execute(state->send(persisted,message)));
                receipt=Objects.requireNonNull(tx.execute(state->recordAck(id,persisted,dispatch)));
            } catch (DataAccessException | org.springframework.transaction.TransactionException writeFailure) {
                // 已提交的原认领可能已完成发包。写回失败也只报告原结果未知，绝不再次调用发送。
                LOG.warn("内部原文消息回执未证：ACK_STORE_OR_PREFLIGHT_ERROR");
                receipt=persisted.receipt();
            }
        }
        if (!"ENQUEUED".equals(receipt.outcome())) {
            return ResponseEntity.status(409).cacheControl(CacheControl.noStore()).body(
                    new ApiResponse<>(false,"QUEUE_OUTCOME_UNKNOWN","内部队列结果未知；仅可用原键复查",receipt));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt));
    }

    private Admission admit(String id,String command,IndependentTextDepartmentApplicationController.Actor caller) {
        var source=source(id,caller);
        var authority=current(source,caller);
        if (!source.equals(readSource(id,caller,true))) throw conflict();
        var previous=load(id);
        if (previous!=null) {
            if (!command.equals(previous.command()) || !caller.bodyHash().equals(previous.commandHash())) throw conflict();
            // 老回执仅原命令读取。换目标、授权版或凭据代次不能把原确认复活。
            if (!previous.authority().equals(authority) || !previous.topic().equals(transport.topic())) throw denied();
            return new Admission(previous,false);
        }
        AuthzRequestScope.requireOperation(OPERATION);
        var key=UUID.randomUUID().toString();
        long now=clock.millis();
        jdbc.update("""
                INSERT INTO marketing_independent_text_department_enqueue
                   (application_id,attempt_id,command_id,command_sha256,scope_sha256,company_id,department_id,
                    actor_user_id,target_id,target_version,grant_version,credential_epoch,topic,claimed_ms,expires_ms,outcome)
                 VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'CLAIMED') ON DUPLICATE KEY UPDATE application_id=application_id
                """,id,key,command,caller.bodyHash(),caller.scopeHash(),caller.company(),caller.department(),
                caller.user(),source.target(),source.targetVersion(),authority.grantVersion(),caller.epoch(),transport.topic(),now,now+CLAIM_MS);
        var stored=load(id);
        if (stored==null || !key.equals(stored.key())) throw conflict();
        return new Admission(stored,true);
    }

    private Message verifyForSend(String id,IndependentTextDepartmentApplicationController.Actor caller,Attempt original) {
        var source=source(id,caller);
        var authority=current(source,caller);
        if (!source.equals(readSource(id,caller,true))) throw conflict();
        var locked=load(id);
        if (locked==null || !locked.equals(original) || !authority.equals(original.authority()) || !"CLAIMED".equals(locked.outcome()))
            throw conflict();
        AuthzRequestScope.requireOperation(OPERATION);
        return new Message(id,source.work(),source.revision(),source.hash(),caller.company(),caller.department(),
                source.target(),source.targetVersion());
    }

    private Dispatch send(Attempt locked,Message message) {
        // 发前最后复核本次签入仍有效。提交后的独立权限变化不伪装为可跨库原子撤回。
        AuthzRequestScope.requireOperation(OPERATION);
        Ack ack=null;
        if (clock.millis()<locked.expiry()) {
            try {
                ack=transport.send(locked.key(),message,locked.expiry());
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                LOG.warn("内部原文消息回执未证：TRANSPORT_INTERRUPTED");
            } catch (Exception unavailable) {
                // 传输超时、不充分的 ACK 与异常都不能作为成功或安全重投的凭证。
                LOG.warn("内部原文消息回执未证：TRANSPORT_EXCEPTION:{}",unavailable.getClass().getSimpleName());
            }
        }
        return new Dispatch(ack,clock.millis());
    }

    private Receipt recordAck(String id,Attempt locked,Dispatch dispatch) {
        var ack=dispatch.ack();
        long now=dispatch.receivedMs();
        boolean enqueued=now<locked.expiry() && clock.millis()<locked.expiry() && validAck(locked.topic(),ack);
        int written=jdbc.update("""
                UPDATE marketing_independent_text_department_enqueue
                SET outcome=?,broker_name=?,message_id=?,queue_id=?,queue_offset=?,recorded_ms=?
                WHERE application_id=? AND attempt_id=? AND outcome='CLAIMED'
                """,enqueued?"ENQUEUED":"OUTCOME_UNKNOWN",enqueued?ack.broker():null,enqueued?ack.messageId():null,
                enqueued?ack.queue():null,enqueued?ack.offset():null,now,id,locked.key());
        if (written!=1 || !enqueued) return locked.receipt();
        return new Receipt(UUID.fromString(id),UUID.fromString(locked.key()),"ENQUEUED",ack);
    }

    private Source readSource(String id,IndependentTextDepartmentApplicationController.Actor caller,boolean lock) {
        return only(jdbc.query("""
                SELECT work_id,original_revision,original_sha256,review_id,decision_id,target_id,target_version
                FROM marketing_independent_text_department_application
                WHERE application_id=? AND company_id=? AND department_id=? AND actor_user_id=?
                """+(lock?" FOR UPDATE":""),(r,n)->new Source(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getLong(7)),id,caller.company(),caller.department(),caller.user()));
    }

    private Source source(String id,IndependentTextDepartmentApplicationController.Actor caller) {
        // 先定位不锁受理行；沿受理同一顺序锁原稿、审核和权限，最后锁受理行回核，避免并发反序。
        // 冻结的素材许可不再复验；原稿摘要和原审核事实仍不能掉包。
        var source=readSource(id,caller,false);
        var editions=jdbc.query("""
                SELECT original_title,original_text FROM marketing_independent_text_draft WHERE work_id=?
                AND company_id=? AND actor_user_id=? AND revision_no=? AND content_sha256=?
                AND origin_evidence='DECLARED_ORIGINAL_TEXT' FOR UPDATE
                """,(r,n)->hash(r.getString(1),r.getString(2)),source.work(),caller.company(),caller.user(),source.revision(),source.hash());
        if (!source.hash().equals(only(editions))) throw denied();
        only(jdbc.query("""
                SELECT d.decision_id FROM marketing_independent_text_review r
                JOIN marketing_independent_text_review_decision d ON d.review_id=r.review_id
                WHERE r.work_id=? AND r.review_id=? AND r.company_id=? AND r.actor_user_id=?
                  AND r.original_revision=? AND r.original_sha256=? AND d.decision_id=?
                  AND d.company_id=r.company_id AND d.reviewer_user_id=r.actor_user_id AND d.decision_code='APPROVE' FOR UPDATE
                """,(r,n)->r.getString(1),source.work(),source.review(),caller.company(),caller.user(),source.revision(),source.hash(),source.decision()));
        return source;
    }

    private Authority current(Source source,IndependentTextDepartmentApplicationController.Actor caller) {
        // 受理没有扩大后续操作者权限；当前人、签入部门及精确目标版都要再次核验。
        only(jdbc.query("""
                SELECT target_id FROM marketing_independent_text_department_target
                WHERE target_id=? AND company_id=? AND department_id=? AND target_version=? AND active=1 FOR UPDATE
                """,(r,n)->r.getString(1),source.target(),caller.company(),caller.department(),source.targetVersion()));
        var grant=only(jdbc.query("""
                SELECT grant_version FROM marketing_independent_text_department_grant
                WHERE target_id=? AND actor_user_id=? AND target_version=? AND credential_epoch=? AND active=1 FOR UPDATE
                """,(r,n)->r.getLong(1),source.target(),caller.user(),source.targetVersion(),caller.epoch()));
        return new Authority(source.target(),source.targetVersion(),grant,caller.epoch());
    }

    private Attempt load(String id) {
        return jdbc.query("""
                SELECT attempt_id,command_id,command_sha256,target_id,target_version,grant_version,credential_epoch,topic,
                       expires_ms,outcome,broker_name,message_id,queue_id,queue_offset
                FROM marketing_independent_text_department_enqueue WHERE application_id=? FOR UPDATE
                """,(r,n)->new Attempt(id,r.getString(1),r.getString(2),r.getString(3),
                new Authority(r.getString(4),r.getLong(5),r.getLong(6),r.getLong(7)),r.getString(8),r.getLong(9),
                r.getString(10),r.getString(11)==null?null:new Ack(r.getString(8),r.getString(11),r.getString(12),r.getInt(13),r.getLong(14))),id)
                .stream().findFirst().orElse(null);
    }

    static boolean validTopic(String topic) { return topic!=null && topic.matches("bk-internal-text-[a-zA-Z0-9_-]{1,76}"); }
    static boolean validAck(String topic,Ack ack) {
        return ack!=null && topic.equals(ack.topic()) && identifier(ack.broker()) && identifier(ack.messageId())
                && ack.queue()>=0 && ack.offset()>=0;
    }
    private static boolean identifier(String value) { return value!=null && value.matches("[A-Za-z0-9_-]{1,128}"); }
    private static String hash(String title,String text) {
        return AuthzCanonicalHash.bodyHash((title.length()+":"+title+text).getBytes(StandardCharsets.UTF_8));
    }
    private static <T>T only(List<T> rows) { if (rows.size()!=1) throw denied(); return rows.get(0); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    interface Transport {
        String topic();
        Ack send(String key,Message message,long deadlineMs) throws Exception;
    }
    record Message(String applicationId,String workId,long revision,String contentSha256,long companyId,long departmentId,
                   String targetId,long targetVersion) {}
    public record Ack(String topic,String broker,String messageId,int queue,long offset) {}
    public record Receipt(UUID applicationId,UUID attemptId,String outcome,Ack ack) {}
    private record Source(String work,long revision,String hash,String review,String decision,String target,long targetVersion) {}
    private record Authority(String target,long targetVersion,long grantVersion,long epoch) {}
    private record Admission(Attempt attempt,boolean fresh) {}
    private record Dispatch(Ack ack,long receivedMs) {}
    private record Attempt(String application,String key,String command,String commandHash,Authority authority,
                           String topic,long expiry,String outcome,Ack ack) {
        Receipt receipt() {
            return new Receipt(UUID.fromString(application),UUID.fromString(key),ack==null?"OUTCOME_UNKNOWN":"ENQUEUED",ack);
        }
    }
}
