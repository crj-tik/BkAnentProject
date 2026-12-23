package com.bkanent.agent.workflow;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Order;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Agent 三个已定义办件族的本地串行准备/生效。未注册统一交接端，既有会话和渠道动作不迁移。 */
final class AgentHrBusinessDomain {
    private static final List<Family> FAMILIES=Arrays.stream(Family.values()).filter(f->f.domain()==Domain.AGENT).toList();
    record Row(Family family,String run,String request,Item item,Long plan,Long login) { }
    record Cut(List<Row> rows,boolean unknown,List<HrHandoffStoreDraftJoin.Link> savedDraftLinks,Map<String,AgentHrScopeAdmission.Prior> inherited) {
        Cut(List<Row> rows,boolean unknown){this(rows,unknown,List.of(),Map.of());}
        Cut(List<Row> rows,boolean unknown,List<HrHandoffStoreDraftJoin.Link> links){this(rows,unknown,links,Map.of());}
        private String coverage(Family family,Target t){
            if(!savedDraftLinks.isEmpty()&&family==Family.AGENT_RECOVERY_AND_OTHER_WORK)
                return savedDraftLinks.size()==1?savedDraftLinks.get(0).pair():HrHandoffStoreDraftJoin.coverage(savedDraftLinks);
            return digest(nativeDigest(t)+"\n"+family.name());
        }
        private String nativeDigest(Target t) {
            var forms=sortedRows().stream().map(r->r.family().name()+":"+r.item().opaqueRef()+":"+r.item().versionDigest()).toList();
            return digest("agent-hr-managed-source:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+String.join("\n",forms));
        }
        List<FamilyCut> familyCuts(Target t){return FAMILIES.stream().map(f->new FamilyCut(f,coverage(f,t),
                sortedRows().stream().filter(r->r.family()==f).map(Row::item).toList(),
                f==Family.AGENT_RECOVERY_AND_OTHER_WORK&&savedDraftLinks.size()>1?savedDraftLinks:List.of())).toList();}
        String source(Target t) {
            return HrHandoffCompletionEvidence.sourceDigest(Domain.AGENT,HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()),familyCuts(t));
        }
        List<Row> sortedRows(){return rows.stream().sorted(Comparator.comparing((Row r)->r.family().ordinal()).thenComparing(r->r.item().opaqueRef())).toList();}
        List<String> familyLines(Family f,Target t) {
            var rs=sortedRows().stream().filter(r->r.family()==f).map(r->r.item().opaqueRef()+":"+r.item().versionDigest()).toList();
            var out=new ArrayList<String>();out.add(f.name()+":"+coverage(f,t)+":"+rs.size());out.addAll(rs);return List.copyOf(out);
        }
    }
    private record Existing(String target,String source,String approval,long receiver,long broker,long shop,String prepared,long preparedAt,String effect) { }
    private final JdbcTemplate jdbc;
    private final long company;
    private final Clock clock;
    private final Pin marketing,auth;
    private final AgentHrDraftBusinessOrigin drafts;
    private final SupervisedPublicationStore clicks;
    private final TransactionTemplate tx,readTx;
    private AgentHrScopeAdmission admission;
    private boolean linkedStoreSave;
    void bindLinkedStoreSave(boolean enabled){linkedStoreSave=enabled;}
    void bindStoreReviews(boolean enabled){drafts.bindStoreReviews(enabled);}
    void bindSiteEvidence(boolean enabled){drafts.bindSiteEvidence(enabled);}
    void bindPublicationFollowUp(boolean enabled){drafts.bindPublicationFollowUp(enabled);}
    void bindScopedAdmission(AgentHrScopeAdmission nativeAdmission){admission=nativeAdmission;}
    AgentHrBusinessDomain(JdbcTemplate jdbc,ObjectMapper json,long company,Pin marketing,Pin auth,Clock clock){
        if(company<1||marketing==null||auth==null||marketing.key().equals(auth.key())||clock==null)throw denied();
        this.jdbc=Objects.requireNonNull(jdbc);this.company=company;this.clock=clock;this.marketing=marketing;this.auth=auth;
        var tm=new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        this.drafts=new AgentHrDraftBusinessOrigin(jdbc,json,company);this.clicks=new SupervisedPublicationStore(jdbc,json,tm);
        tx=new TransactionTemplate(tm);tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
        readTx=new TransactionTemplate(tm);readTx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        readTx.setReadOnly(true);readTx.setTimeout(4);
    }
    Cut observe(Target t){outside(t);return Objects.requireNonNull(tx.execute(status->cut(t,false,clock.millis())));}
    List<FamilyCut> verifiedVacantScope(Target t){
        outside(t);
        try {
            return Objects.requireNonNull(readTx.execute(x->{
                return boundedCut(t,false,clock.millis()).familyCuts(t);
            }));
        } catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException noNativeSource){throw unavailable();}
    }
    private Cut boundedCut(Target t,boolean lock,long cutAt){
        if(admission==null){if(verifiedVacant(t))return new Cut(List.of(),false);throw unavailable();}
        var scope=admission.lineage(t);
        if(admission.closedExceptDrafts(t,List.of(),scope))return new Cut(List.of(),false);
        if(!linkedStoreSave)throw unavailable();
        // 全量真实、无活租约的 SAVE 恢复逐项入账；不接旧 session、登录或发布动作。
        var captured=drafts.cut(t,cutAt,lock,scope.inherited(),scope.retired());
        if(captured.unknown()||captured.items().isEmpty()||captured.items().size()>64
                ||captured.items().stream().anyMatch(x->scope.inherited().containsKey(x.run())&&!scope.inherited().get(x.run()).request().equals(x.request())))throw unavailable();
        var keys=captured.items().stream().map(x->new AgentHrScopeAdmission.DraftKey(x.run(),x.request())).toList();
        if(!admission.closedExceptDrafts(t,keys,scope))throw unavailable();
        var rows=captured.items().stream().map(d->new Row(Family.AGENT_RECOVERY_AND_OTHER_WORK,d.run(),d.request(),scope.inherited().containsKey(d.run())
                ?new Item(d.item().opaqueRef(),digest(d.item().versionDigest()+"\n"+scope.inherited().get(d.run()).binding())):d.item(),null,null)).toList();
        var links=HrHandoffStoreDraftJoin.ordered(captured.items().stream().map(AgentHrDraftBusinessOrigin.Recovery::link).toList());
        return new Cut(rows,false,links,scope.inherited());
    }
    private boolean verifiedVacant(Target t){
        if(admission!=null)return admission.vacant(t);
        String actor=Long.toString(t.source().outgoing());
        // 各原生权威存在且同一事务内排除旧、旁路和接手过的办件；任何未识别行不是空。
        // 这里只允许物理无办件这一闭合分支，历史或当前任何一项仍由完整归属读判，不转移私人会话。
        return Integer.valueOf(0).equals(jdbc.queryForObject("""
          SELECT CASE WHEN EXISTS(SELECT 1 FROM agent_supervised_draft_workflow WHERE actor_id=?)
            OR EXISTS(SELECT 1 FROM agent_supervised_draft_command_origin WHERE actor_id=?)
            OR EXISTS(SELECT 1 FROM agent_hr_draft_original_scope WHERE actor_id=?)
            OR EXISTS(SELECT 1 FROM agent_supervised_publication_workflow WHERE actor_id=?)
            OR EXISTS(SELECT 1 FROM agent_supervised_publication_command WHERE prepare_actor_id=?)
            OR EXISTS(SELECT 1 FROM agent_supervised_publication_click_origin WHERE actor_id=?)
            OR EXISTS(SELECT 1 FROM agent_supervised_publication_login_origin WHERE actor_id=?)
            OR EXISTS(SELECT 1 FROM agent_orchestration_run WHERE user_id=?)
            OR EXISTS(SELECT 1 FROM agent_workflow_checkpoint c WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=c.task_id))
            OR EXISTS(SELECT 1 FROM agent_workflow_approval_claim a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.task_id))
            OR EXISTS(SELECT 1 FROM agent_task_artifact a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.task_id))
            OR EXISTS(SELECT 1 FROM agent_tool_invocation a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.run_id))
            OR EXISTS(SELECT 1 FROM agent_skill_snapshot a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.run_id))
            OR EXISTS(SELECT 1 FROM agent_async_task WHERE user_id=? OR user_id IS NULL)
            OR EXISTS(SELECT 1 FROM agent_async_workflow WHERE user_id=? OR user_id IS NULL)
            OR EXISTS(SELECT 1 FROM agent_hr_publication_follow_up WHERE receiver_user=?)
            OR EXISTS(SELECT 1 FROM agent_hr_business_domain_state d JOIN agent_hr_business_domain_items i
                 ON i.case_ref=d.case_ref AND i.version_no=d.version_no WHERE d.receiver_user=?)
            THEN 1 ELSE 0 END
            """,Integer.class,actor,actor,actor,actor,actor,actor,actor,actor,actor,actor,t.source().outgoing(),t.source().outgoing()));
    }
    String apply(Order o,boolean allowVacant) {
        if(o==null)throw denied();var t=o.target();outside(t);long broker=o.verify(marketing,auth,clock.instant());
        return Objects.requireNonNull(tx.execute(status->{
            if(admission!=null)admission.lock(t);
            var last=existing(t);
            String prepared=digest("agent-hr-domain-prepared:v1\n"+t.binding()+"\n"+o.source()+"\n"+o.approved()+"\n"+broker);
            if(last!=null&&(!last.target().equals(t.binding())||!last.source().equals(o.source())||!last.approval().equals(o.approved())
                    ||last.receiver()!=t.source().receiver()||last.broker()!=broker||last.shop()!=t.originalStore()||!prepared.equals(last.prepared())))
                throw conflict();
            boolean preparing=o.effect()==Effect.PREPARED_NO_EFFECT;
            if(!preparing&&(last==null||!prepared.equals(o.prepares().get(Domain.AGENT))))throw conflict();
            String ref=t.source().caseRef().toString();
            if(!preparing&&last.effect()!=null){
                if(!last.effect().equals(committed(o,prepared)))throw conflict();
                o.verify(marketing,auth,clock.instant());return last.effect();
            }
            long now=clock.millis();
            // 服务重启或过截止，只能用已提交准备中原时间核对结构。命令验签与可见权限仍用真实当前时间。
            // 未生效前的活盘点一律查当前；不能用这个分支形成新接受、延长期限或重开外部动作。
            long observedAt=preparing?now:last.preparedAt();
            if(observedAt<=0||observedAt>now)throw conflict();
            // 完整签发目前只接原店确无办件；有未知或非空不进入这条已接入的执行分支。
            Cut cut;
            if(admission==null)cut=cut(t,true,observedAt);
            else {
                if(!allowVacant)throw unavailable();
                cut=boundedCut(t,true,observedAt);
                if(!preparing)admission.requireHeld(t,prepared);
            }
            if(!preparing){
                long activationUpperMillis=Math.multiplyExact(Math.addExact(o.activation().issued(),1),1000);
                for(var r:cut.rows())if(r.login()!=null&&activationUpperMillis>r.login())throw conflict();
            }
            if(cut.unknown()||(cut.rows().isEmpty()&&(!allowVacant||!verifiedVacant(t)))||!o.source().equals(cut.source(t))||!matches(o,cut))throw unavailable();
            if(!preparing || last!=null) checkPersisted(t,cut);
            if(preparing&&last==null){
                if(jdbc.update("""
                       INSERT INTO agent_hr_business_domain_state(case_ref,version_no,target_digest,source_digest,approved_digest,receiver_user,
                           receiver_broker,original_store,prepared_receipt,prepared_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?)
                       """,ref,t.version(),t.binding(),o.source(),o.approved(),t.source().receiver(),broker,t.originalStore(),prepared,observedAt)!=1)throw conflict();
                for(var r:cut.rows())if(jdbc.update("""
                       INSERT INTO agent_hr_business_domain_items(case_ref,version_no,family,original_run,original_request,item_ref,item_version,
                            plan_deadline_ms,login_deadline_ms) VALUES(?,?,?,?,?,?,?,?,?)
                       """,ref,t.version(),r.family().name(),r.run(),r.request(),r.item().opaqueRef(),r.item().versionDigest(),r.plan(),r.login())!=1)
                    throw conflict();
            }
            if(preparing){
                if(admission!=null)admission.reserve(t,prepared);
                o.verify(marketing,auth,clock.instant());return prepared;
            }
            String result=committed(o,prepared);
            // 单事务切换三族站内跟进标记、归属及原期限；原命令、审批、登录和投递信息一律不改。
            if(jdbc.update("""
                    UPDATE agent_hr_business_domain_state SET effect_receipt=?
                     WHERE case_ref=? AND version_no=? AND target_digest=? AND prepared_receipt=? AND effect_receipt IS NULL
                    """,result,ref,t.version(),t.binding(),prepared)!=1)throw conflict();
            if(admission!=null)for(var row:cut.rows())admission.advance(t,row,cut.inherited().get(row.run()));
            o.verify(marketing,auth,clock.instant());return result;
        }));
    }
    void lockStoreDraftActor(String actor){if(linkedStoreSave&&admission!=null)admission.lockStoreDraftActor(actor);}
    void requireUnreserved(String run,boolean publication){
        // 仅由真实业务命令已锁原流程行之后调用；读/原键返回自然经过正常权限，亦不拦 Auth 紧急停权。
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw denied();
        if(!publication&&linkedStoreSave&&admission!=null){
            if(!admission.releaseStoreDraft(run))throw conflict();
            return;
        }
        if(!Integer.valueOf(0).equals(jdbc.queryForObject("""
              SELECT COUNT(*) FROM agent_hr_business_domain_items WHERE original_run=? AND ((family='AGENT_RECOVERY_AND_OTHER_WORK' AND ?=0)
                   OR (family IN ('AGENT_WAIT_LOGIN','AGENT_UNKNOWN_RESULT') AND ?=1))
              """,Integer.class,run,publication?1:0,publication?1:0)))throw conflict();
    }
    private Cut cut(Target t,boolean lock,long publicationCutoff){
        String actor=Long.toString(t.source().outgoing());
        if(lock&&jdbc.queryForList("SELECT run_id FROM agent_supervised_publication_workflow WHERE actor_id=? ORDER BY run_id LIMIT 65 FOR UPDATE",
                String.class,actor).size()>64)return new Cut(List.of(),true);
        var draft=drafts.cut(t,clock.millis(),lock);
        var pub=clicks.readHrOriginalClicks(actor,company,publicationCutoff,64);
        if(pub==null)return new Cut(List.of(),true);
        var rows=new ArrayList<Row>();
        for(var d:draft.items())rows.add(new Row(Family.AGENT_RECOVERY_AND_OTHER_WORK,d.run(),d.request(),d.item(),null,null));
        var seen=new HashSet<String>();boolean unknown=draft.unknown();
        var subject=new HrHandoffAgentPrepareRpc.Subject(t.source());
        for(var f:pub){
            var original=f.originalPrepare();
            var ids=jdbc.query("""
                        SELECT o.run_id,o.request_id FROM agent_supervised_publication_click_origin o
                         WHERE o.actor_id=? AND o.company_id=? AND o.department_id=? AND o.task_id=? AND o.message_id=? AND o.wait_message_id=?
                        """,(r,n)->List.of(r.getString(1),r.getString(2)),actor,company,original.department(),original.task(),f.click(),f.parentWait());
            if(ids.size()!=1||!seen.add(ids.get(0).get(0))){unknown=true;continue;}
            boolean login=f.stage()==HrHandoffAgentPrepareRpc.ClickStage.ORIGINAL_WAIT_LOGIN;
            rows.add(new Row(login?Family.AGENT_WAIT_LOGIN:Family.AGENT_UNKNOWN_RESULT,ids.get(0).get(0),ids.get(0).get(1),
                    new Item(f.stationPointer(subject),f.join(subject)),original.deadlineMillis(),login?f.deadline():null));
        }
        return new Cut(List.copyOf(rows),unknown||rows.size()>64);
    }
    private Existing existing(Target t){
        var rows=jdbc.query("""
             SELECT target_digest,source_digest,approved_digest,receiver_user,receiver_broker,original_store,prepared_receipt,prepared_at_ms,effect_receipt
               FROM agent_hr_business_domain_state WHERE case_ref=? AND version_no=? FOR UPDATE
             """,(r,n)->new Existing(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getString(7),r.getLong(8),r.getString(9)),
                   t.source().caseRef().toString(),t.version());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private void checkPersisted(Target t,Cut cut){
        var rows=jdbc.query("""
             SELECT family,original_run,original_request,item_ref,item_version,plan_deadline_ms,login_deadline_ms
              FROM agent_hr_business_domain_items WHERE case_ref=? AND version_no=? ORDER BY item_ref
             """,(r,n)->new Row(Family.valueOf(r.getString(1)),r.getString(2),r.getString(3),new Item(r.getString(4),r.getString(5)),
                    r.getObject(6,Long.class),r.getObject(7,Long.class)),t.source().caseRef().toString(),t.version());
        if(rows.size()!=cut.rows().size()||!new HashSet<>(rows).equals(new HashSet<>(cut.rows())))throw conflict();
    }
    private static boolean matches(Order o,Cut cut){
        // 只接受已真实签准的完整归档中 Agent 一段的确切值与成员次序。
        var lines=Arrays.asList(o.manifest().split("\n",-1));
        if(lines.isEmpty()||!lines.get(0).equals("HR_CASE_SET_V1:"+HrHandoffCompletionEvidence.caseKey(o.target().source(),o.target().originalStore())))return false;
        var key="AGENT:"+o.source();int i=lines.indexOf(key);
        if(i<1||i!=lines.lastIndexOf(key))return false;
        var expected=new ArrayList<String>();for(var f:FAMILIES)expected.addAll(cut.familyLines(f,o.target()));
        return lines.subList(i+1,lines.size()).equals(expected); // Agent 是规范归档的最后域。
    }
    private static String committed(Order o,String prepared){
        return digest("agent-hr-domain-effective:v1\n"+prepared+"\n"+o.activation().request()+"\n"+o.activation().previousStep());
    }
    private void outside(Target t){if(t==null||t.source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw denied();}
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static boolean hash(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
