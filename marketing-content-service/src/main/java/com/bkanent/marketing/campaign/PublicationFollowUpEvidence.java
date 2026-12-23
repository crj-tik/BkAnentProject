package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.*;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.digest;

/** 只核已落库的申请及原队列事实，不请求发送器，不重新核发原材料权利。 */
public final class PublicationFollowUpEvidence {
    public static final String SWITCH="handoff.hr-rehearsal.marketing-publication-v2-follow-up-enabled";
    private static final String APPLICATION="marketing.publication.apply-v2";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final PublicationApplicationLedger ledger;
    public PublicationFollowUpEvidence(JdbcTemplate jdbc,ObjectMapper json){
        this.jdbc=Objects.requireNonNull(jdbc);this.json=Objects.requireNonNull(json);
        this.ledger=new PublicationApplicationLedger(Objects.requireNonNull(jdbc.getDataSource()),Clock.systemUTC());
    }
    public void requireInstalled(){
        var exact=jdbc.query("""
                SELECT migration_id,file_sha256,check_sha256 FROM bk_schema_migration WHERE migration_id=?
                """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3)),"marketing-hr-v2-publication-follow-up-20261223-v1");
        String catalog=jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) c->
                "MySQL".equals(c.getMetaData().getDatabaseProductName())?c.getCatalog():"");
        if(!"bk_marketing".equals(catalog)||!exact.equals(List.of(List.of("marketing-hr-v2-publication-follow-up-20261223-v1",
                "5f9c2c0a71377908c152af356da552c87ec0bf0ee43088a99ee098138b2b4a7b","cd57376bcd3a2a4cec75a10474f93d362c9d7985c1d2bd921038ae8392126b29"))))throw unavailable();
    }
    public record Origin(String id,long company,long author,long store,long broker,String task,String immutable,List<String> grants){}
    public record Queue(String state,String key,String receipt,Long deadline,String immutable,boolean replaced){
        public boolean open(){return !replaced&&!"ENQUEUED".equals(state);}
    }
    private record App(String state,long owner,long company,String raw,String requestKey,long checked,String contract){}
    private record Source(long user,long store,long broker,String task,String hash){}
    private record Attempt(String key,String receipt,String logical,int sequence,String predecessor,String command,String commandSha,
            String acceptance,String approval,long company,long dept,long operator,long owner,String target,long targetVersion,long claimed,long expires,
            String state,Long finished,String topic,String broker,String brokerMessage,Integer queue,Long offset){}
    private App app(String id){
        exactUuid(id);
        var a=one(jdbc.query("""
                SELECT state,applicant_user_id,company_id,outcome_json,LOWER(HEX(request_key)),checked_at_ms,contract_version
                FROM marketing_v2_publication_application WHERE application_id=?
                """,(r,n)->new App(r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),r.getLong(6),r.getString(7)),id));
        if(a.checked()<1||a.raw()==null||!hex(a.requestKey())||a.contract()!=null&&!"2.0".equals(a.contract()))throw unavailable();
        return a;
    }
    public Origin origin(String id){
        var a=app(id);
        if(!"ACCEPTED".equals(a.state()))throw unavailable();
        var o=one(jdbc.query("""
                SELECT author_id,original_store,original_broker,application_task_id,accepted_sha256
                FROM marketing_v2_publication_site_origin WHERE application_id=? AND company_id=?
                """,(r,n)->new Source(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5)),id,a.company()));
        var sealed=ledger.readAccepted(exactUuid(id),a.company());
        var p=sealed.value().evidence();
        if(o.user()!=a.owner()||o.store()<1||o.broker()<1||!o.hash().equals(sealed.digest())
                ||!digest(p.input().requestId()).equals(a.requestKey())
                ||!p.input().channel().equals(p.scope().channel())||!p.input().targetRef().equals(p.scope().targetRef())
                ||p.targetEvidence().confirmedBy()==a.owner()||p.targetEvidence().confirmedBy()<1||p.targetEvidence().department()<1
                ||p.targetEvidence().targetVersion()<1||p.targetEvidence().grantVersion()<1)throw unavailable();
        var task=task(o.task(),a.owner());
        var input=task.path("payload");
        var draft=p.input().draft();
        if(!p.input().requestId().equals(input.path("requestId").textValue())
                ||!p.scope().targetRef().equals(input.path("targetRef").textValue())||!p.scope().channel().equals(input.path("channel").textValue())
                ||!sameDraft(input.path("2.0".equals(a.contract())?"reviewedDraft":"draft"),draft)
                ||!Objects.toString(a.contract(),"1.0").equals(task.path("contractVersion").textValue()))throw unavailable();
        var out=terminalResult(o.task(),"ACCEPTED",id);
        var r=out.path("accepted");
        if(!Long.toString(a.owner()).equals(r.path("applicantUserId").textValue())
                ||r.path("applicationVersion").asLong()!=sealed.value().applicationVersion()
                ||!sameDraft(r.path("draft"),draft)||!sameSource(r.path("sourceEvidence"),p.source())
                ||!p.scope().targetRef().equals(r.path("targetRef").textValue())||!p.scope().channel().equals(r.path("channel").textValue()))
            throw unavailable();
        var grants=p.authorizations().stream().map(PublicationApplicationAuthorization.Authorization::grant)
                .filter(Objects::nonNull).map(g->g.grantId().toString()).distinct().sorted().toList();
        return new Origin(id,a.company(),a.owner(),o.store(),o.broker(),o.task(),digest(String.join("\n","marketing-v2-original:v1",id,
                Long.toString(a.company()),Long.toString(a.owner()),Long.toString(o.store()),Long.toString(o.broker()),sealed.digest(),
                a.requestKey(),digest(task.toString()),digest(out.toString()))),grants);
    }
    /** 只有与真实终态回执和原请求完全相符的退回件才记为历史，不产生候补或再次待办。 */
    public String returnedTask(String id,long owner,long company){
        var a=app(id);
        if(!"RETURNED_TO_DRAFT".equals(a.state())||a.owner()!=owner||a.company()!=company||attempt(id)!=null)throw unavailable();
        var candidates=jdbc.query("""
                SELECT task_id,initial_request_json FROM marketing_workflow_draft_task
                 WHERE owner_user_id=? AND action_name='marketing.publication.apply-v2' AND stage='DONE'
                 ORDER BY task_id LIMIT 129
                """,(r,n)->List.of(r.getString(1),r.getString(2)),owner);
        if(candidates.size()>128)throw unavailable();
        var matched=candidates.stream().filter(x->{var t=read(x.get(1));var req=t.path("payload").path("requestId").textValue();
            return req!=null&&digest(req).equals(a.requestKey())&&Objects.toString(a.contract(),"1.0").equals(t.path("contractVersion").textValue());}).toList();
        var idTask=one(matched).get(0);task(idTask,owner);
        var acceptedOutcome=read(a.raw());var result=terminalResult(idTask,"RETURNED_TO_DRAFT",null);
        var x=result.path("workingDraft").path("ref");var y=acceptedOutcome.path("workingDraft");
        if(!x.isObject()||!y.isObject()||!Objects.equals(x.path("contentId").textValue(),y.path("contentId").textValue())
                ||x.path("revision").asLong(-1)!=y.path("revision").asLong(-2)
                ||!Objects.equals(x.path("contentHash").textValue(),y.path("contentHash").textValue())
                ||!result.path("unauthorizedMaterialIds").isArray()
                ||!result.path("unauthorizedMaterialIds").equals(acceptedOutcome.path("unauthorizedMaterialIds")))throw unavailable();
        return idTask;
    }
    public Queue queue(Origin o){
        var snap=ledger.readAccepted(exactUuid(o.id()),o.company());
        var p=snap.value().evidence();
        var a=attempt(o.id());
        if(a==null)return new Queue("ACCEPTED",null,null,null,digest("accepted-without-attempt:v1\n"+o.immutable()),false);
        var d=p.input().draft();
        var approval=one(jdbc.query("""
                SELECT a.approval_id,a.confirmed_listing_snapshot_json FROM marketing_workflow_draft_approval a
                JOIN marketing_workflow_draft_revision v ON v.content_id=a.content_id AND v.revision_no=a.revision_no
                WHERE a.content_id=? AND a.revision_no=? AND v.content_hash=? AND a.owner_user_id=?
                """,(r,n)->List.of(r.getString(1),r.getString(2)),d.contentId(),d.revision(),d.contentHash(),o.author()));
        var expectedLogical=digest(String.join(":",Long.toString(o.company()),Long.toString(o.author()),p.scope().channel(),
                p.scope().targetRef(),d.contentId(),Long.toString(d.revision())));
        if(!sameFlatSource(read(approval.get(1)),p.source())||!approval.get(0).equals(a.approval())
                ||!snap.digest().equals(a.acceptance())||a.owner()!=o.author()||a.company()!=o.company()
                ||a.dept()!=p.targetEvidence().department()||a.operator()!=p.targetEvidence().confirmedBy()
                ||!p.scope().targetRef().equals(a.target())||a.targetVersion()!=p.targetEvidence().targetVersion()
                ||!expectedLogical.equals(a.logical())||!hex(a.commandSha())||a.claimed()<p.checkedAt().toEpochMilli()||a.expires()<=a.claimed())throw unavailable();
        exactUuid(a.key());exactUuid(a.receipt());exactUuid(a.command());
        boolean claimed="CLAIMED".equals(a.state()),sent="ENQUEUED".equals(a.state());
        if(!Set.of("CLAIMED","ENQUEUED","NOT_SENT","OUTCOME_UNKNOWN").contains(a.state())
                ||claimed!=(a.finished()==null)||a.finished()!=null&&a.finished()<a.claimed()
                ||(sent?(blank(a.topic())||blank(a.broker())||blank(a.brokerMessage())||a.queue()==null||a.queue()<0||a.offset()==null||a.offset()<0)
                :(a.topic()!=null||a.broker()!=null||a.brokerMessage()!=null||a.queue()!=null||a.offset()!=null)))throw unavailable();
        var grants=jdbc.query("""
                SELECT material_uuid,material_version,grant_id,expires_ms
                FROM marketing_v2_publication_queue_grant WHERE message_key=? ORDER BY material_uuid
                """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),Objects.toString(r.getObject(4,Long.class),"-")),a.key());
        var expected=p.authorizations().stream().filter(e->e.grant()!=null)
                .sorted(Comparator.comparing(e->e.material().workUuid().toString())).map(e->List.of(e.material().workUuid().toString(),
                        Long.toString(e.material().version()),e.grant().grantId().toString(),e.grant().expiresAt()==null?"-":
                                Long.toString(e.grant().expiresAt().toEpochMilli()))).toList();
        if(!grants.equals(expected))throw unavailable();
        if(a.predecessor()==null){if(a.sequence()!=1)throw unavailable();}
        else {
            var prior=one(jdbc.query("""
                    SELECT logical_key,sequence_no,state,finished_ms FROM marketing_v2_publication_queue_attempt WHERE message_key=?
                    """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),Objects.toString(r.getObject(4,Long.class),"-")),a.predecessor()));
            if(a.sequence()<2||!a.logical().equals(prior.get(0))||!Integer.toString(a.sequence()-1).equals(prior.get(1))
                    ||!"NOT_SENT".equals(prior.get(2))||!prior.get(3).matches("[1-9][0-9]{0,17}")
                    ||p.checkedAt().toEpochMilli()<=Long.parseLong(prior.get(3)))throw unavailable();
        }
        var next=jdbc.query("""
                SELECT logical_key,sequence_no,company_id,applicant_user_id FROM marketing_v2_publication_queue_attempt WHERE predecessor_key=?
                """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),a.key());
        if(!next.isEmpty()&&(!"NOT_SENT".equals(a.state())||!next.equals(List.of(List.of(a.logical(),Integer.toString(Math.addExact(a.sequence(),1)),
                Long.toString(a.company()),Long.toString(a.owner()))))))throw unavailable();
        return new Queue(a.state(),a.key(),a.receipt(),a.expires(),digest(String.join("\n","marketing-v2-queue-for-hr:v1",a.key(),a.receipt(),
                a.logical(),Integer.toString(a.sequence()),Objects.toString(a.predecessor(),"-"),a.command(),a.commandSha(),a.approval(),
                Long.toString(a.dept()),Long.toString(a.operator()),a.target(),Long.toString(a.targetVersion()),Long.toString(a.claimed()),
                Long.toString(a.expires()),a.state(),Objects.toString(a.finished(),"-"),Objects.toString(a.topic(),"-"),Objects.toString(a.broker(),"-"),
                Objects.toString(a.brokerMessage(),"-"),Objects.toString(a.queue(),"-"),Objects.toString(a.offset(),"-"))),!next.isEmpty());
    }
    private Attempt attempt(String id){
        var rows=jdbc.query("""
                SELECT message_key,receipt_id,logical_key,sequence_no,predecessor_key,command_id,command_sha256,acceptance_sha256,
                       approval_id,company_id,department_id,operator_user_id,applicant_user_id,target_id,target_version,claimed_ms,expires_ms,
                       state,finished_ms,broker_topic,broker_name,broker_message_id,broker_queue_id,broker_offset
                FROM marketing_v2_publication_queue_attempt WHERE application_id=?
                """,(r,n)->new Attempt(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getString(5),r.getString(6),r.getString(7),
                r.getString(8),r.getString(9),r.getLong(10),r.getLong(11),r.getLong(12),r.getLong(13),r.getString(14),r.getLong(15),
                r.getLong(16),r.getLong(17),r.getString(18),r.getObject(19,Long.class),r.getString(20),r.getString(21),r.getString(22),
                r.getObject(23,Integer.class),r.getObject(24,Long.class)),id);
        return rows.isEmpty()?null:one(rows);
    }
    private JsonNode task(String task,long owner){
        var x=read(one(jdbc.queryForList("""
                SELECT initial_request_json FROM marketing_workflow_draft_task
                WHERE task_id=? AND owner_user_id=? AND action_name=? AND stage='DONE'
                """,String.class,task,owner,APPLICATION)));
        if(!task.equals(x.path("messageId").textValue())||!APPLICATION.equals(x.path("action").textValue())
                ||!x.path("idempotencyKey").equals(x.path("payload").path("requestId")))throw unavailable();
        return x;
    }
    private JsonNode terminalResult(String task,String state,String id){
        var rows=jdbc.queryForList("""
                SELECT result_json FROM marketing_workflow_draft_receipt WHERE task_id=? ORDER BY request_message_id LIMIT 17
                """,String.class,task);
        if(rows.size()>16)throw unavailable();
        return one(rows.stream().map(this::read).filter(r->"SUCCEEDED".equals(r.path("status").textValue()))
                .map(r->r.path("payload")).filter(n->state.equals(n.path("state").textValue())
                    &&(id==null||id.equals(n.path("accepted").path("applicationId").textValue()))).distinct().toList());
    }
    private JsonNode read(String s){try{return Objects.requireNonNull(json.readTree(s));}
        catch(com.fasterxml.jackson.core.JsonProcessingException|NullPointerException malformed){throw unavailable();}}
    private static boolean sameDraft(JsonNode n,PublicationApplicationAuthorization.Draft d){
        return d.contentId().equals(n.path("contentId").textValue())&&d.revision()==n.path("revision").asLong()
                &&d.contentHash().equals(n.path("contentHash").textValue());
    }
    private static boolean sameSource(JsonNode n,PublicationApplicationAuthorization.BusinessSource a){
        return a.listingId().equals(n.path("listingId").textValue())&&a.version().equals(n.path("version").textValue())&&a.digest().equals(n.path("digest").textValue());
    }
    private static boolean sameFlatSource(JsonNode n,PublicationApplicationAuthorization.BusinessSource a){
        return a.listingId().equals(n.path("listingId").textValue())&&a.version().equals(n.path("listingVersion").textValue())&&a.digest().equals(n.path("contentHash").textValue());
    }
    private static UUID exactUuid(String id){try{var u=UUID.fromString(id);if(!u.toString().equals(id))throw unavailable();return u;}
        catch(IllegalArgumentException|NullPointerException e){throw unavailable();}}
    private static <T>T one(List<T> rows){if(rows.size()!=1)throw unavailable();return rows.get(0);}
    private static boolean hex(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static boolean blank(String s){return s==null||s.isBlank();}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
