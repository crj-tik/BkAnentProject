package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.ListingAcceptedPublicationCheck;
import com.bkanent.marketing.draft.AiImageClaims;
import com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import static com.bkanent.marketing.campaign.PublicationApplicationV2.*;

/** 只消费 6.3 已受理原件，在同一原部门授权链下最多尝试一次内部发送。 */
@RestController
@ConditionalOnProperty(name="marketing.publication.application-v2-queue.enabled",havingValue="true")
public class AcceptedPublicationQueue {
    static final String ROUTE=ListingAcceptedPublicationCheck.ROOT+"{applicationId}/queue-confirmations/{commandId}";
    private static final long CLAIM_MS=12_000;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ObjectReader commandReader;
    private final TransactionTemplate tx;
    private final TransactionTemplate outside;
    private final PublicationApplicationLedger ledger;
    private final PublicationApplicationV2 applications;
    private final AcceptedPublicationListingSource listing;
    private final ReviewedImageArtifacts artifacts;
    private final ObjectProvider<RocketMqPublicationQueue> queues;
    private final Clock clock=Clock.systemUTC();

    public AcceptedPublicationQueue(JdbcTemplate jdbc,ObjectMapper json,PlatformTransactionManager manager,
            PublicationApplicationV2 applications,AcceptedPublicationListingSource listing,ReviewedImageArtifacts artifacts,
            ObjectProvider<RocketMqPublicationQueue> queues) {
        this.jdbc=jdbc;this.json=json;this.applications=applications;this.listing=listing;this.artifacts=artifacts;this.queues=queues;
        this.commandReader=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.ledger=new PublicationApplicationLedger(Objects.requireNonNull(jdbc.getDataSource()),clock);
        this.tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.outside=new TransactionTemplate(manager);
        outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    @PutMapping(path=ROUTE,consumes="application/json")
    public ResponseEntity<ApiResponse<Receipt>> confirm(@PathVariable("applicationId") String applicationId,
            @PathVariable("commandId") String commandId,@RequestBody byte[] body) {
        var app=uuid(applicationId);
        var command=uuid(commandId).toString();
        String path=ListingAcceptedPublicationCheck.path(applicationId,command);
        var actor=scope(DEPT,"PUT",path);
        var digest=AuthzCanonicalHash.bodyHash(body);
        if(!digest.equals(AuthzRequestScope.requireOriginalIngress().binding().bodyHash()))throw denied();
        var opt=proposal(body);
        var accepted=ledger.readAccepted(app,actor.company());
        var proof=accepted.value().evidence();
        requireOperator(proof,actor);
        var stored=transact(()->{
            requireTarget(proof,actor);
            return byApplication(applicationId,true);
        });
        // 历史回执不重做素材许可或房源；调用者本人、路由、持有原键仍须经当次签名校验。
        if(stored.isPresent())return response(replay(stored.get(),command,digest,accepted));
        var queue=queues.getIfUnique();
        if(queue==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var admission=transact(()->admit(accepted,actor,path,command,digest,opt.previous()));
        if(!admission.fresh())return response(admission.attempt().receipt());
        var attempt=admission.attempt();
        JsonNode payload;
        try {
            payload=transact(()->beforeSend(accepted,attempt,actor,path));
            if(clock.millis()>=attempt.expires())return response(finish(attempt,"NOT_SENT",null));
            if(!actor.equals(scope(DEPT,"PUT",path)))return response(finish(attempt,"NOT_SENT",null));
        } catch(AuthzException|org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException rejected) {
            // 尚未进发送器，才有确证能说明未发送；此后所有不确定均留原键，不能重新领取。
            return response(finish(attempt,"NOT_SENT",null));
        }
        BrokerAck ack;
        try {
            ack=outside.execute(ignored->queue.enqueueAcceptedApplication(payload,attempt.key(),Instant.ofEpochMilli(attempt.expires())));
        } catch(RuntimeException unknown) {ack=null;}
        return response(finish(attempt,ack==null?"OUTCOME_UNKNOWN":"ENQUEUED",ack));
    }

    private Admission admit(PublicationApplicationLedger.StoredAcceptance stored,Principal actor,String path,
                            String command,String bodyDigest,String predecessor) {
        var value=stored.value();var p=value.evidence();
        String app=value.applicationId().toString();
        Approved approved=approved(p);
        requireTarget(p,actor);
        var concurrent=byApplication(app,true);
        if(concurrent.isPresent()) {
            replay(concurrent.get(),command,bodyDigest,stored);
            return new Admission(concurrent.get(),false);
        }
        listing.verify(value.applicationId(),command,p,actor);
        requireSameActor(path,actor);
        var business=hash(String.join(":",Long.toString(actor.company()),Long.toString(p.scope().applicantUserId()),
                p.scope().channel(),p.scope().targetRef(),p.input().draft().contentId(),Long.toString(p.input().draft().revision())));
        var last=lastAttempt(business);
        int seq=1;
        if(last.isPresent()){
            var prior=last.get();
            // 真实明确未发才允许人工使用重新核权的新受理。ACK 或未知不能当作可重发证据。
            if(predecessor==null||!predecessor.equals(prior.key())||!"NOT_SENT".equals(prior.state())||prior.finished()==null
                    ||p.checkedAt().toEpochMilli()<=prior.finished()||app.equals(prior.app()))throw conflict();
            seq=Math.incrementExact(prior.sequence());
        }else if(predecessor!=null)throw conflict();
        String key=UUID.randomUUID().toString(),receipt=UUID.randomUUID().toString();
        long now=clock.millis(),until=Math.addExact(now,CLAIM_MS);
        jdbc.update("""
            INSERT INTO marketing_v2_publication_queue_attempt(application_id,message_key,receipt_id,logical_key,sequence_no,
                predecessor_key,command_id,command_sha256,acceptance_sha256,approval_id,company_id,department_id,
                operator_user_id,applicant_user_id,target_id,target_version,claimed_ms,expires_ms,state)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'CLAIMED')
            """,app,key,receipt,business,seq,predecessor,command,bodyDigest,stored.digest(),approved.id(),actor.company(),
                actor.department(),actor.actor(),p.scope().applicantUserId(),p.scope().targetRef(),p.targetEvidence().targetVersion(),now,until);
        for(var authorization:p.authorizations()){
            var g=authorization.grant(); if(g==null)continue;
            var m=authorization.material();
            jdbc.update("""
                INSERT INTO marketing_v2_publication_queue_grant(message_key,material_uuid,material_version,grant_id,expires_ms)
                VALUES(?,?,?,?,?)
                """,key,m.workUuid().toString(),m.version(),g.grantId().toString(),
                g.expiresAt()==null?null:g.expiresAt().toEpochMilli());
        }
        return new Admission(byApplication(app,true).orElseThrow(),true);
    }

    private JsonNode beforeSend(PublicationApplicationLedger.StoredAcceptance stored,Attempt prior,Principal actor,String path) {
        var value=stored.value(); var p=value.evidence();
        var approved=approved(p);
        requireTarget(p,actor);
        var current=byApplication(prior.app(),true).orElseThrow(AcceptedPublicationQueue::missing);
        if(!prior.equals(current)||!stored.digest().equals(current.evidenceHash())||!approved.id().equals(current.approval())
                ||!"CLAIMED".equals(current.state())||clock.millis()>=current.expires())throw conflict();
        listing.verify(value.applicationId(),current.command(),p,actor);
        requireSameActor(path,actor);
        var d=p.input().draft();var s=p.source();
        // 站内只有可复核引用、受理/审核号、图版及审核字节摘要，不包含正文、私图、地址、原凭证或站外账号。
        var packet=json.createObjectNode().put("schemaVersion",2).put("type","INTERNAL_V2_APPLICATION_REQUESTED")
                .put("messageKey",current.key()).put("receiptId",current.receiptId())
                .put("applicationId",prior.app()).put("applicationVersion",value.applicationVersion()).put("acceptedSha256",stored.digest())
                .put("approvalId",approved.id()).put("companyId",Long.toString(actor.company()))
                .put("departmentId",Long.toString(actor.department())).put("applicantUserId",Long.toString(p.scope().applicantUserId()))
                .put("operatorUserId",Long.toString(actor.actor())).put("targetId",p.scope().targetRef())
                .put("targetVersion",p.targetEvidence().targetVersion()).put("channel",p.scope().channel());
        packet.putObject("draft").put("contentId",d.contentId()).put("revision",d.revision()).put("contentHash",d.contentHash());
        packet.putObject("source").put("listingId",s.listingId()).put("listingVersion",s.version()).put("contentHash",s.digest());
        var images=packet.putArray("images");int pos=0;
        for(var m:p.authorizations().stream().map(PublicationApplicationAuthorization.Authorization::material)
                .filter(x->x.slot()==PublicationApplicationAuthorization.Slot.IMAGE).toList()){
            images.addObject().put("assetId",m.workUuid().toString()).put("version",m.version()).put("contentHash",m.contentHash())
                    .put("reviewedSha256",approved.images().get(pos++));
        }
        return packet;
    }

    private void requireTarget(PublicationApplicationAuthorization.ReadyForAtomicAcceptance p,Principal actor) {
        requireOperator(p,actor);
        var fixed=p.targetEvidence();
        var current=applications.appTarget(actor.company(),p.scope().targetRef());
        if(current.department()!=fixed.department()||current.version()!=fixed.targetVersion()||current.grant()!=fixed.grantVersion()
                ||current.confirmedBy()!=fixed.confirmedBy()||current.epoch()!=actor.epoch())throw denied();
    }
    private static void requireOperator(PublicationApplicationAuthorization.ReadyForAtomicAcceptance p,Principal actor) {
        if(p.scope().companyId()!=actor.company()||p.targetEvidence().confirmedBy()!=actor.actor()
                ||p.scope().applicantUserId()==actor.actor()||actor.department()==null||actor.department()!=p.targetEvidence().department())
            throw denied();
    }

    private Approved approved(PublicationApplicationAuthorization.ReadyForAtomicAcceptance p) {
        var d=p.input().draft();var s=p.source();
        var rows=jdbc.query("""
              SELECT a.approval_id,r.draft_json,a.confirmed_listing_snapshot_json
              FROM marketing_workflow_draft w JOIN marketing_workflow_draft_revision r
                ON w.content_id=r.content_id AND w.current_revision=r.revision_no
              JOIN marketing_workflow_draft_approval a ON a.content_id=r.content_id AND a.revision_no=r.revision_no
              JOIN marketing_workflow_draft_task t ON t.task_id=a.task_id
              WHERE r.content_id=? AND r.revision_no=? AND r.content_hash=? AND w.owner_user_id=?
                AND a.owner_user_id=w.owner_user_id AND t.owner_user_id=a.owner_user_id AND t.stage='DONE'
                AND t.action_name IN ('marketing.draft.submit','marketing.draft.submit-with-images',
                    'marketing.draft.submit-with-licensed-images') FOR UPDATE
              """,(rs,n)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)},d.contentId(),d.revision(),
                d.contentHash(),p.scope().applicantUserId());
        if(rows.size()!=1)throw conflict();
        var row=rows.get(0);var draft=parse(row[1]);var listing=parse(row[2]);var refs=draft.path("assetRefs");
        if(!d.equals(ref(draft.path("ref")))||!s.listingId().equals(listing.path("listingId").textValue())
                ||!s.version().equals(listing.path("listingVersion").textValue())||!s.digest().equals(listing.path("contentHash").textValue())
                ||!refs.isArray()||AiImageClaims.misrepresents(draft)||p.authorizations().isEmpty())throw conflict();
        var body=p.authorizations().get(0).material();
        if(body.slot()!=PublicationApplicationAuthorization.Slot.BODY||!body.contentHash().equals(hash(draft.path("body").asText()))
                ||p.authorizations().size()!=1+refs.size())throw conflict();
        for(int i=0;i<refs.size();i++){
            var expected=p.authorizations().get(i+1).material();var image=refs.get(i);
            if(expected.slot()!=PublicationApplicationAuthorization.Slot.IMAGE||!expected.workUuid().toString().equals(image.path("assetId").textValue())
                    ||expected.version()!=image.path("version").longValue()||!expected.contentHash().equals(image.path("contentHash").textValue())
                    ||!artifacts.isCurrent(new ImageRef(expected.workUuid(),expected.version(),expected.contentHash())))throw conflict();
        }
        List<String> hashes=refs.isEmpty()?List.of():artifacts.verifiedRenderedHashes(d.contentId(),d.revision(),draft);
        if(hashes.size()!=refs.size())throw conflict();
        return new Approved(row[0],hashes);
    }

    private Receipt finish(Attempt attempt,String state,BrokerAck ack) {
        try {
            return transact(()->{
                // 只有原领取者手里的真实 ACK 可以结束对应尝试。晚回执不改授权快照，也绝不新发。
                jdbc.update("""
                      UPDATE marketing_v2_publication_queue_attempt SET state=?,finished_ms=?,broker_topic=?,broker_name=?,
                        broker_message_id=?,broker_queue_id=?,broker_offset=?
                      WHERE message_key=? AND application_id=? AND state='CLAIMED'
                      """,state,clock.millis(),ack==null?null:ack.topic(),ack==null?null:ack.broker(),
                            ack==null?null:ack.id(),ack==null?null:ack.queue(),ack==null?null:ack.offset(),attempt.key(),attempt.app());
                return byApplication(attempt.app(),true).orElseThrow().receipt();
            });
        }catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException unavailable){
            return attempt.receipt();
        }
    }
    private static Receipt replay(Attempt attempt,String command,String hash,PublicationApplicationLedger.StoredAcceptance accepted) {
        if(!attempt.command().equals(command)||!attempt.commandHash().equals(hash)||!attempt.evidenceHash().equals(accepted.digest()))throw conflict();
        return attempt.receipt();
    }

    private Optional<Attempt> byApplication(String id,boolean lock) {
        return read("WHERE application_id=?"+(lock?" FOR UPDATE":""),id);
    }
    private Optional<Attempt> lastAttempt(String logicalKey) {
        return read("WHERE logical_key=? ORDER BY sequence_no DESC LIMIT 1 FOR UPDATE",logicalKey);
    }
    private Optional<Attempt> read(String clause,String key) {
        return jdbc.query("""
              SELECT application_id,message_key,receipt_id,sequence_no,command_id,command_sha256,acceptance_sha256,
                 approval_id,expires_ms,state,finished_ms,broker_topic,broker_name,broker_message_id,broker_queue_id,broker_offset
              FROM marketing_v2_publication_queue_attempt
              """+clause,(r,n)->new Attempt(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getString(5),
                r.getString(6),r.getString(7),r.getString(8),r.getLong(9),r.getString(10),r.getObject(11,Long.class),
                r.getString(12)==null?null:new BrokerAck(r.getString(12),r.getString(13),r.getString(14),r.getInt(15),r.getLong(16))),key)
                .stream().findFirst();
    }

    private Proposal proposal(byte[] bytes){
        JsonNode n;
        try{n=commandReader.readValue(bytes);}catch(java.io.IOException malformed){throw invalid();}
        if(n==null||!n.isObject()||!(n.size()==1||n.size()==2)||!n.path("confirm").isBoolean()||!n.path("confirm").booleanValue()
                ||n.size()==2&&!n.path("priorAttemptId").isTextual())throw invalid();
        return new Proposal(n.has("priorAttemptId")?uuid(n.path("priorAttemptId").textValue()).toString():null);
    }
    private JsonNode parse(String raw){
        try{return json.readTree(raw);}catch(JsonProcessingException malformed){throw denied();}
    }
    private static void requireSameActor(String path,Principal actor){
        if(!actor.equals(scope(DEPT,"PUT",path)))throw denied();
    }
    private static AuthzException missing(){return denied();}
    private <T>T transact(java.util.function.Supplier<T> action){
        return Objects.requireNonNull(tx.execute(ignored->action.get()));
    }
    private static ResponseEntity<ApiResponse<Receipt>> response(Receipt receipt){
        if("ENQUEUED".equals(receipt.status()))return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt));
        return ResponseEntity.status(409).cacheControl(CacheControl.noStore()).body(new ApiResponse<>(false,
                receipt.status(),"NOT_SENT".equals(receipt.status())?"原尝试未发送，重新核权后可申请确认":"原键结果未知，不重发",receipt));
    }

    public record BrokerAck(String topic,String broker,String id,int queue,long offset) { }
    public record Receipt(String applicationId,String messageKey,String receiptId,String status,boolean externalPublished,BrokerAck brokerAck) { }
    private record Approved(String id,List<String> images) { }
    private record Proposal(String previous) { }
    private record Admission(Attempt attempt,boolean fresh) { }
    private record Attempt(String app,String key,String receiptId,int sequence,String command,String commandHash,
                    String evidenceHash,String approval,long expires,String state,Long finished,BrokerAck ack) {
        Receipt receipt(){return new Receipt(app,key,receiptId,"CLAIMED".equals(state)||"OUTCOME_UNKNOWN".equals(state)
                ?"QUEUE_OUTCOME_UNKNOWN":state,false,ack);}
    }
}
