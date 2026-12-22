package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.ApiResponse;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.Authorization;
import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.ReadyForAtomicAcceptance;
import static com.bkanent.marketing.campaign.PublicationApplicationV2.*;

/** 只从真实站内展示或原 MQ 确认反查，既不发消息，也不修改既有处置。 */
@RestController
@ConditionalOnProperty(name="marketing.publication.application-v2-loss-read.enabled",havingValue="true")
public final class AcceptedPublicationLossRead {
    private static final String ROOT="/marketing/publication/v2/targets/";
    private static final String SUFFIX="/rights-losses/";
    private static final int PAGE=24;
    private final JdbcTemplate jdbc;
    private final PublicationApplicationV2 applications;
    private final PublicationApplicationLedger ledger;
    private final SiteDisplayGrantContinuity continuity;
    private final TransactionTemplate tx;
    private final Clock clock=Clock.systemUTC();

    public AcceptedPublicationLossRead(JdbcTemplate jdbc,PublicationApplicationV2 applications,
            PlatformTransactionManager manager) {
        this.jdbc=jdbc;this.applications=applications;
        this.ledger=new PublicationApplicationLedger(Objects.requireNonNull(jdbc.getDataSource()),clock);
        this.continuity=new SiteDisplayGrantContinuity(jdbc);
        this.tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @GetMapping(ROOT+"{targetId}"+SUFFIX+"{applicantId}/{workUuid}/{after}")
    public ResponseEntity<ApiResponse<Page>> find(@PathVariable("targetId") String target,
            @PathVariable("applicantId") String rawApplicant,@PathVariable("workUuid") String rawWork,
            @PathVariable("after") String after) {
        uuid(target);
        UUID work=uuid(rawWork);
        long applicant=positiveId(rawApplicant);
        String start="start".equals(after)?"":uuid(after).toString();
        String path=ROOT+target+SUFFIX+rawApplicant+"/"+work+"/"+after;
        try {
            var page=Objects.requireNonNull(tx.execute(ignored->{
                var access=allow(target,applicant,path);
                var rows=candidates(access,applicant,target,work,start);
                var items=new ArrayList<Loss>();
                long seen=clock.millis();
                for(var app:rows.stream().limit(PAGE).toList()) {
                    var accepted=ledger.readAccepted(uuid(app),access.actor().company());
                    var p=accepted.value().evidence();
                    requireApp(p,access,applicant,target);
                    var matches=p.authorizations().stream().filter(a->a.material().workUuid().equals(work)).toList();
                    if(matches.size()!=1)throw unavailable();
                    var auth=matches.get(0);
                    int position=p.authorizations().indexOf(auth);
                    // 独立自作没有他人许可；共用核验仍会拦没有可信来源的记录。
                    var gap=continuity.firstGap(p,auth,seen,false);
                    if(gap.isEmpty())continue;
                    var loss=event(p,auth,gap.get());
                    site(accepted,auth,position,loss,seen).ifPresent(items::add);
                    if(access.target()!=null) queue(accepted,auth,loss).ifPresent(items::add);
                }
                if(!access.equals(allow(target,applicant,path)))throw denied();
                return new Page(applicant,work.toString(),PublicationWorkGrantLedger.CHANNEL,target,
                        List.copyOf(items),rows.size()>PAGE?rows.get(PAGE-1):null);
            }));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(page));
        } catch(DataAccessException|org.springframework.transaction.TransactionException e) {
            throw unavailable();
        }
    }

    private Access allow(String target,long applicant,String path) {
        if(AuthzRequestScope.actorId()==applicant)
            return new Access(scope(WRITE,"GET",path),null);
        var actor=scope(DEPT,"GET",path);
        var grant=applications.appTarget(actor.company(),target);
        if(!Objects.equals(actor.department(),grant.department())||actor.actor()!=grant.confirmedBy()
                ||actor.epoch()!=grant.epoch())throw denied();
        return new Access(actor,grant);
    }

    private List<String> candidates(Access access,long applicant,String target,UUID work,String after) {
        // 从实际使用表起证；旧草稿、受理未送、未发和 ACK 未知均不能生成结果。
        var args=new ArrayList<Object>(List.of(access.actor().company(),applicant,after,target,
                PublicationWorkGrantLedger.CHANNEL,work.toString()));
        String dept="";
        if(access.target()!=null) {
            dept="""
                OR EXISTS(SELECT 1 FROM marketing_v2_publication_queue_attempt q
                    JOIN marketing_v2_publication_queue_grant g ON g.message_key=q.message_key
                    WHERE q.application_id=a.application_id AND q.state='ENQUEUED' AND g.material_uuid=?)
                """;
            args.add(work.toString());
        }
        String pin="";
        if(access.target()!=null) {
            var bound=access.target();
            pin="""
                AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.outcome_json,'$.evidence.targetEvidence.targetVersion')) AS UNSIGNED)=?
                AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.outcome_json,'$.evidence.targetEvidence.grantVersion')) AS UNSIGNED)=?
                AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.outcome_json,'$.evidence.targetEvidence.confirmedBy')) AS UNSIGNED)=?
                AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.outcome_json,'$.evidence.targetEvidence.department')) AS UNSIGNED)=?
                """;
            args.addAll(List.of(bound.version(),bound.grant(),bound.confirmedBy(),bound.department()));
        }
        return jdbc.queryForList("""
            SELECT a.application_id FROM marketing_v2_publication_application a
            WHERE a.company_id=? AND a.applicant_user_id=? AND a.application_id>? AND a.state='ACCEPTED'
            AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.outcome_json,'$.evidence.scope.targetRef')) AS BINARY)=CAST(? AS BINARY)
            AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.outcome_json,'$.evidence.scope.channel')) AS BINARY)=CAST(? AS BINARY)
            AND (EXISTS(SELECT 1 FROM marketing_v2_publication_site_display d
                JOIN marketing_v2_publication_site_material m ON m.display_id=d.display_id
                WHERE d.application_id=a.application_id AND m.work_uuid=?)
            """+dept+") "+pin+" ORDER BY a.application_id LIMIT "+(PAGE+1),String.class,args.toArray());
    }

    private static void requireApp(ReadyForAtomicAcceptance p,Access access,long applicant,String target) {
        var s=p.scope();var held=access.target();var frozen=p.targetEvidence();
        if(s.companyId()!=access.actor().company()||s.applicantUserId()!=applicant
                ||!s.targetRef().equals(target)||!PublicationWorkGrantLedger.CHANNEL.equals(s.channel()))throw unavailable();
        if(held!=null&&(held.department()!=frozen.department()||held.version()!=frozen.targetVersion()
                ||held.grant()!=frozen.grantVersion()||held.confirmedBy()!=frozen.confirmedBy()))throw denied();
    }

    private Event event(ReadyForAtomicAcceptance p,Authorization auth,SiteDisplayGrantContinuity.Gap gap) {
        var m=auth.material();var s=p.scope();
        var rows=jdbc.query("""
            SELECT g.expires_at_ms,g.revoked_at_ms,x.revoked_at_ms
            FROM marketing_publication_work_grant g JOIN marketing_publication_work_grant_proof x
                ON x.grant_id=g.grant_id AND x.company_id=g.company_id AND x.granted_by_user_id=g.approver_user_id
            WHERE g.grant_id=? AND g.company_id=? AND g.grantee_user_id=? AND g.work_uuid=? AND g.channel=?
            """,(r,n)->new GrantEnd(r.getObject(1,Long.class),r.getObject(2,Long.class),r.getObject(3,Long.class)),
            gap.grant(),s.companyId(),s.applicantUserId(),m.workUuid().toString(),s.channel());
        if(rows.size()!=1)throw unavailable();
        var end=rows.get(0);
        if(!Objects.equals(end.revoke(),end.proofRevoke()))throw unavailable();
        boolean revoked=end.revoke()!=null&&(end.expiry()==null||end.revoke()<=end.expiry());
        Long expected=revoked?end.revoke():end.expiry();
        if(expected==null||expected!=gap.at())throw unavailable();
        return new Event(gap.grant(),gap.at(),revoked?"REVOKED":"EXPIRED");
    }

    private java.util.Optional<Loss> site(PublicationApplicationLedger.StoredAcceptance a,Authorization auth,int pos,Event loss,long seen) {
        var p=a.value().evidence();var m=auth.material();
        var rows=jdbc.query("""
            SELECT d.display_id,d.shown_at_ms,d.publisher_id,o.accepted_sha256,o.company_id,o.author_id,
                   s.position_no,s.work_version,s.source_sha256,s.original_grant_id,
                   h.display_id AS current_display,
                   (SELECT MIN(n.shown_at_ms) FROM marketing_v2_publication_site_display n
                       WHERE n.logical_key=d.logical_key AND n.shown_at_ms>d.shown_at_ms) AS replaced_at,
                   b.loss_ms AS body_loss_at,x.loss_ms,x.loss_grant_id,x.withdrawn_ms
            FROM marketing_v2_publication_site_display d
            JOIN marketing_v2_publication_site_origin o ON o.application_id=d.application_id
            LEFT JOIN marketing_v2_publication_site_head h ON h.logical_key=d.logical_key
            JOIN marketing_v2_publication_site_material s ON s.display_id=d.display_id AND s.work_uuid=?
            LEFT JOIN marketing_v2_publication_site_loss b ON b.display_id=d.display_id AND b.position_no=0
            LEFT JOIN marketing_v2_publication_site_loss x ON x.display_id=s.display_id AND x.position_no=s.position_no
            WHERE d.application_id=?
            """,(r,n)->new Site(r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),r.getLong(5),r.getLong(6),
                r.getInt(7),r.getLong(8),r.getString(9),r.getString(10),r.getString(11),
                r.getObject(12,Long.class),r.getObject(13,Long.class),r.getObject(14,Long.class),
                r.getString(15),r.getObject(16,Long.class)),m.workUuid().toString(),a.value().applicationId().toString());
        if(rows.isEmpty())return java.util.Optional.empty();
        var row=rows.get(0);
        if(rows.size()!=1||!a.digest().equals(row.digest())||row.company()!=p.scope().companyId()
                ||row.author()!=p.scope().applicantUserId()||row.operator()!=p.targetEvidence().confirmedBy()
                ||row.position()!=pos||row.version()!=m.version()||!m.contentHash().equals(row.hash())
                ||!auth.grant().grantId().toString().equals(row.originalGrant())
                ||row.head()==null||row.id().equals(row.head())!=(row.replaced()==null)||loss.at()<row.shown())throw unavailable();
        // 已被新版或整份正文失权结束的展示，不再把随后事件计作这个旧版的实际失权。
        if(row.replaced()!=null&&loss.at()>=row.replaced())return java.util.Optional.empty();
        if(pos>0) {
            // 正文已失权会结束全部展示，即使独立处置任务暂未写入正文的历史行。
            var body=p.authorizations().get(0);
            var lost=continuity.firstGap(p,body,seen,false);
            if(row.bodyLoss()!=null&&(lost.isEmpty()||lost.get().at()!=row.bodyLoss()))throw unavailable();
            if(lost.isPresent()&&loss.at()>lost.get().at())return java.util.Optional.empty();
        }
        if(row.lost()!=null&&(row.lost()!=loss.at()||!loss.grant().equals(row.lossGrant())))throw unavailable();
        return java.util.Optional.of(item(a,auth,loss,"SITE_DISPLAY",row.id(),null,null,null,
                row.withdrawn()==null?"PENDING":"WITHDRAWN"));
    }

    private java.util.Optional<Loss> queue(PublicationApplicationLedger.StoredAcceptance a,Authorization auth,Event loss) {
        var p=a.value().evidence();var m=auth.material();var s=p.scope();var fixed=p.targetEvidence();
        var rows=jdbc.query("""
            SELECT q.message_key,q.receipt_id,q.finished_ms,q.acceptance_sha256,q.company_id,
                   q.department_id,q.operator_user_id,q.applicant_user_id,q.target_id,q.target_version,
                   g.material_version,g.grant_id,g.expires_ms
            FROM marketing_v2_publication_queue_attempt q
            JOIN marketing_v2_publication_queue_grant g ON g.message_key=q.message_key
            WHERE q.application_id=? AND q.state='ENQUEUED' AND g.material_uuid=?
            """,(r,n)->new QueueAck(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getLong(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getString(9),r.getLong(10),r.getLong(11),
                r.getString(12),r.getObject(13,Long.class)),a.value().applicationId().toString(),m.workUuid().toString());
        if(rows.isEmpty())return java.util.Optional.empty();
        var row=rows.get(0);var original=auth.grant();
        if(rows.size()!=1||!a.digest().equals(row.digest())||row.finished()<p.checkedAt().toEpochMilli()
                ||row.company()!=s.companyId()||row.department()!=fixed.department()||row.operator()!=fixed.confirmedBy()
                ||row.applicant()!=s.applicantUserId()||!row.target().equals(s.targetRef())||row.targetVersion()!=fixed.targetVersion()
                ||row.materialVersion()!=m.version()||!original.grantId().toString().equals(row.grant())
                ||!Objects.equals(row.expires(),original.expiresAt()==null?null:original.expiresAt().toEpochMilli()))throw unavailable();
        return java.util.Optional.of(item(a,auth,loss,"MQ_ACK_HISTORY",null,row.key(),row.receipt(),row.finished(),"ACKNOWLEDGED"));
    }

    private static Loss item(PublicationApplicationLedger.StoredAcceptance row,Authorization auth,Event event,
            String kind,String display,String key,String receipt,Long ack,String state) {
        var d=row.value().evidence().input().draft();var m=auth.material();
        return new Loss(row.value().applicationId().toString(),d.contentId(),d.revision(),m.slot().name(),m.version(),
                m.contentHash(),auth.grant().grantId().toString(),event.grant(),event.reason(),event.at(),
                kind,state,display,key,receipt,ack);
    }

    private static long positiveId(String raw) {
        if(raw==null||!raw.matches("[1-9][0-9]{0,18}"))throw invalid();
        try{return Long.parseLong(raw);}catch(NumberFormatException bad){throw invalid();}
    }

    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private record Access(Principal actor,Target target) { }
    private record GrantEnd(Long expiry,Long revoke,Long proofRevoke) { }
    private record Event(String grant,long at,String reason) { }
    private record Site(String id,long shown,long operator,String digest,long company,long author,int position,long version,
                        String hash,String originalGrant,String head,Long replaced,Long bodyLoss,Long lost,String lossGrant,Long withdrawn) { }
    private record QueueAck(String key,String receipt,long finished,String digest,long company,long department,long operator,
                            long applicant,String target,long targetVersion,long materialVersion,String grant,Long expires) { }
    public record Page(long applicantUserId,String workUuid,String channel,String targetId,List<Loss> items,String nextAfter) { }
    public record Loss(String applicationId,String draftId,long draftVersion,String slot,long materialVersion,String contentHash,
                       String acceptedGrantId,String lossGrantId,String reason,long lossEpochMs,String useKind,String state,
                       String displayId,String messageKey,String receiptId,Long acknowledgedEpochMs) { }
}
