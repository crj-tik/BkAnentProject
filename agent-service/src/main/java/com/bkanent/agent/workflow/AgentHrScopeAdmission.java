package com.bkanent.agent.workflow;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 受管原店的事务准入证明。只记元数据，不读私会话、原始参数或凭据。 */
public final class AgentHrScopeAdmission {
    public static final String SWITCH="handoff.hr-rehearsal.agent-scoped-admission-enabled";
    public enum Kind {
        ROOT("agent_orchestration_run","run_id","user_id"),
        ASYNC_TASK("agent_async_task","async_task_id","user_id"),
        ASYNC_WORKFLOW("agent_async_workflow","async_workflow_id","user_id"),
        SUPERVISED_DRAFT("agent_supervised_draft_workflow","run_id","actor_id"),
        SUPERVISED_PUBLICATION("agent_supervised_publication_workflow","run_id","actor_id");
        private final String table,key,actor;
        Kind(String table,String key,String actor){this.table=table;this.key=key;this.actor=actor;}
    }
    private record Site(long store,String digest){}
    private record Held(long store,UUID ref,long version,String target,String receipt){}
    private final JdbcTemplate jdbc;
    private final long company;
    private final boolean mysql;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final HrHandoffEffectiveVisibilityRpc visibility;
    private final Pin marketing,signer;
    private final PrivateKey key;
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw conflict();partial=Objects.requireNonNull(value);}
    void requireOldScope(Target target){
        lock(target);for(var previous:held(target.source().outgoing(),target.originalStore()))release(target.source().outgoing(),previous);
    }
    AgentHrScopeAdmission(JdbcTemplate j,long c,HrHandoffEffectiveVisibilityRpc visibility,Pin marketing,Pin signer,PrivateKey key,Clock time){
        this.jdbc=Objects.requireNonNull(j);this.company=c;this.clock=time;this.visibility=visibility;this.marketing=marketing;this.signer=signer;this.key=key;
        mysql=Boolean.TRUE.equals(j.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection ->
                connection.getMetaData().getDatabaseProductName().equalsIgnoreCase("MySQL")));
        var tm=new DataSourceTransactionManager(Objects.requireNonNull(j.getDataSource()));
        tx=new TransactionTemplate(tm);tx.setTimeout(4);
    }
    /** 原业务插入和精确原店凭据同一事务；已有原键只重放，不补记或改写历史。 */
    public <T> T create(Kind kind,String id,String subject,Supplier<T> write){
        if(kind==null||id==null||!id.matches("[A-Za-z0-9._:-]{1,128}")||subject==null||!subject.matches("[1-9][0-9]{0,18}"))throw denied();
        final long actor;
        try{actor=Long.parseLong(subject);}catch(NumberFormatException bad){throw denied();}
        var live=creationSite(kind,id,actor);
        return tx.execute(state->{
            lockActor(actor);
            var before=nativeOwner(kind,id);
            if(!before.isEmpty()){
                if(!before.equals(List.of(subject)))throw denied();
                return write.get();
            }
            if(partial!=null)partial.allowScope(actor,live==null?null:live.store());
            for(var prior:held(actor,live==null?null:live.store()))release(actor,prior);
            var out=write.get();
            if(!nativeOwner(kind,id).equals(List.of(subject)))throw conflict();
            if(live!=null){
                if(!live.equals(creationSite(kind,id,actor)))throw denied();
                if(jdbc.update("""
                      INSERT INTO agent_hr_scope_admission(kind,entry_id,actor_id,company_id,original_store,ingress_digest)
                      VALUES(?,?,?,?,?,?)
                    """,kind.name(),id,actor,company,live.store(),live.digest())!=1)throw conflict();
            }
            return out;
        });
    }
    void lock(Target t){
        if(t==null||company!=t.source().company())throw denied();
        if(partial==null){lockActor(t.source().outgoing());return;}
        lockActor(Math.min(t.source().outgoing(),t.source().receiver()));
        lockActor(Math.max(t.source().outgoing(),t.source().receiver()));
        partial.allowIncomingHandoff(t.source().outgoing(),t.originalStore());partial.allowScope(t.source().receiver(),t.originalStore());
        for(var held:held(t.source().receiver(),t.originalStore()))release(t.source().receiver(),held);
    }
    private void lockActor(long actor){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw denied();
        jdbc.update("INSERT INTO agent_hr_scope_actor_lock(actor_id) VALUES(?) ON DUPLICATE KEY UPDATE actor_id=actor_id",actor);
        var actual=jdbc.queryForList("SELECT actor_id FROM agent_hr_scope_actor_lock WHERE actor_id=? FOR UPDATE",Long.class,actor);
        if(!actual.equals(List.of(actor)))throw conflict();
    }
    void reserve(Target t,String prepared){
        // 与实际 Agent PREPARE 的来源重核和回执写入共用 actor 锁；不改现有事项或经营权。
        lock(t);
        long actor=t.source().outgoing(),shop=t.originalStore();
        if(partial!=null)partial.allowScope(actor,shop);
        var previous=held(actor,shop);
        if(!previous.isEmpty()){
            var h=previous.get(0);
            if(h.ref().equals(t.source().caseRef())&&h.version()==t.version()&&h.target().equals(t.binding())&&h.receipt().equals(prepared))return;
            release(actor,h);
        }
        if(jdbc.update("""
             INSERT INTO agent_hr_scope_reservation(actor_id,company_id,original_store,case_ref,version_no,target_digest,prepared_digest)
             VALUES(?,?,?,?,?,?,?)
            """,actor,company,shop,t.source().caseRef().toString(),t.version(),t.binding(),prepared)!=1)throw conflict();
    }
    void requireHeld(Target t,String prepared){
        lock(t);
        var all=held(t.source().outgoing(),t.originalStore());
        if(all.size()!=1)throw conflict();
        var h=all.get(0);
        if(!h.ref().equals(t.source().caseRef())||h.version()!=t.version()||!h.target().equals(t.binding())||!h.receipt().equals(prepared))throw conflict();
    }
    void lockStoreDraftActor(String signedActor){
        try{lockActor(Long.parseLong(signedActor));}catch(NumberFormatException malformed){throw denied();}
    }
    void requireCompletedEffect(Target t,String effect){
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.AGENT,t.source().caseRef(),t.version(),t.binding(),effect,
                clock.instant(),signer.id(),key);
        var proof=visibility.check(q);if(proof==null)throw conflict();proof.verify(q,marketing,clock.instant());
    }
    void requireStoreDraftForHandoff(Target t,String run){
        var prior=current(t,run);
        if(prior!=null){
            if(prior.receiver()!=t.source().outgoing()||prior.shop()!=t.originalStore())throw conflict();
            return; // 只承接实际已生效职责；旧原SAVE仍禁重发。
        }
        if(!releaseStoreDraft(run))throw conflict();
    }
    boolean releaseStoreDraft(String run){
        if(partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("STORE_SAVE_RUN",run));
        var current=jdbc.query("""
             SELECT d.case_ref,d.version_no,d.target_digest,d.prepared_receipt,d.original_store,d.effect_receipt,w.actor_id
              FROM agent_hr_business_domain_state d JOIN agent_hr_business_domain_items i
                ON i.case_ref=d.case_ref AND i.version_no=d.version_no
              JOIN agent_supervised_draft_workflow w ON w.run_id=i.original_run
             WHERE i.original_run=? AND i.family='AGENT_RECOVERY_AND_OTHER_WORK' LIMIT 2 FOR UPDATE
             """,(r,n)->new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7)},run);
        if(current.isEmpty())return true;if(current.size()!=1||current.get(0)[5]!=null)return false;
        var x=current.get(0);long who=Long.parseLong(x[6]),shop=Long.parseLong(x[4]),version=Long.parseLong(x[1]);
        lockActor(who);
        var exact=new Held(shop,UUID.fromString(x[0]),version,x[2],x[3]);
        var holds=held(who,shop);
        if(!holds.equals(List.of(exact)))throw conflict();
        // 只有真实中央为过期/拒绝原同版签释放证明，才解除待办预留；业务命令一字未删。
        release(who,exact);
        if(jdbc.update("DELETE FROM agent_hr_business_domain_items WHERE case_ref=? AND version_no=? AND original_run=? AND family='AGENT_RECOVERY_AND_OTHER_WORK'",
                x[0],version,run)!=1||jdbc.update("DELETE FROM agent_hr_business_domain_state WHERE case_ref=? AND version_no=? AND target_digest=? AND prepared_receipt=? AND effect_receipt IS NULL",
                x[0],version,x[2],x[3])!=1)throw conflict();
        return true;
    }
    record DraftKey(String run,String request) { }
    record Prior(String run,String request,String actor,long shop,long receiver,String ref,long version,
                 String target,String receipt,String item,String itemVersion,boolean explicit,String prepared) {
        String binding() {
            return HrHandoffCompletionEvidence.digest(String.join("\n",ref,Long.toString(version),target,receipt,item,itemVersion));
        }
    }
    record Lineage(Map<String,Prior> inherited,Set<String> retired) { }
    private record Head(String ref,long version) { }
    /** 已有原件的当前责任证明只认确切已生效回执；无登记或未办结不作为空。 */
    Lineage lineage(Target t) {
        long outgoing=t.source().outgoing();
        var relevant=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
            SELECT DISTINCT i.original_run FROM agent_hr_business_domain_items i
            JOIN agent_hr_business_domain_state d ON d.case_ref=i.case_ref AND d.version_no=i.version_no
            LEFT JOIN agent_supervised_draft_workflow w ON w.run_id=i.original_run
            WHERE i.family='AGENT_RECOVERY_AND_OTHER_WORK' AND (d.receiver_user=? OR w.actor_id=?)
            AND NOT(d.case_ref=? AND d.version_no=?) ORDER BY i.original_run /* HR_PAGE */
            """,String.class,outgoing,Long.toString(outgoing),t.source().caseRef().toString(),t.version());
        var inherited=new TreeMap<String,Prior>();var retired=new TreeSet<String>();
        for(String run:relevant){
            var p=current(t,run);
            if(p==null)continue; // 已获真实释放签名的未生效成员仍留历史，不算已接手。
            if(p.receiver()==outgoing && p.shop()==t.originalStore())inherited.put(run,p);
            else if(p.actor().equals(Long.toString(outgoing)))retired.add(run);
        }
        return new Lineage(Map.copyOf(inherited),Set.copyOf(retired));
    }
    // 当前真实接手链只重核本页实际运行ID；不能把别人的私工作带入，也不能用页代替全域闭合检查。
    Lineage lineagePage(Target t,List<String> runs){
        if(t==null||company!=t.source().company()||!TransactionSynchronizationManager.isActualTransactionActive()
                ||runs==null||runs.isEmpty()||runs.size()>HrHandoffJdbcPages.PAGE_SIZE||!runs.equals(runs.stream().distinct().sorted().toList()))throw conflict();
        var inherited=new TreeMap<String,Prior>();var retired=new TreeSet<String>();long outgoing=t.source().outgoing();
        for(String run:runs){
            var prior=current(t,run);
            if(prior!=null){
                if(prior.receiver()==outgoing&&prior.shop()==t.originalStore())inherited.put(run,prior);
                else if(prior.actor().equals(Long.toString(outgoing)))retired.add(run);
                else throw conflict();
            }else if(!exists("SELECT 1 FROM agent_hr_scope_admission WHERE kind='SUPERVISED_DRAFT' AND "
                    +sameText("entry_id","?")+" AND actor_id=? AND company_id=? AND original_store=? AND CHAR_LENGTH(ingress_digest)=64",
                    run,outgoing,company,t.originalStore()))throw conflict();
        }
        return new Lineage(Map.copyOf(inherited),Set.copyOf(retired));
    }
    private Prior current(Target t,String run) {
        var heads=jdbc.query("""
            SELECT case_ref,version_no FROM agent_hr_current_member WHERE original_run=? AND family='AGENT_RECOVERY_AND_OTHER_WORK'
            """,(r,n)->new Head(r.getString(1),r.getLong(2)),run);
        if(heads.size()>1)throw conflict();
        // 升级前历史主键只允许一笔；缺少现行指针不允许猜测多笔历史的先后次序。
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT d.case_ref,d.version_no,d.target_digest,d.effect_receipt,d.receiver_user,d.original_store,
                   i.original_run,i.original_request,i.item_ref,i.item_version,w.actor_id,d.prepared_receipt
              FROM agent_hr_business_domain_state d JOIN agent_hr_business_domain_items i
               ON i.case_ref=d.case_ref AND i.version_no=d.version_no
              JOIN agent_supervised_draft_workflow w ON w.run_id=i.original_run
              JOIN agent_hr_draft_original_scope o ON o.run_id=i.original_run AND o.request_id=i.original_request
               AND o.actor_id=w.actor_id AND o.company_id=? AND o.original_store=d.original_store
             WHERE i.original_run=? AND i.family='AGENT_RECOVERY_AND_OTHER_WORK'
               AND NOT(d.case_ref=? AND d.version_no=?) ORDER BY d.case_ref,d.version_no /* HR_PAGE */
            """,(r,n)->new Prior(r.getString(7),r.getString(8),r.getString(11),r.getLong(6),r.getLong(5),r.getString(1),
                    r.getLong(2),r.getString(3),r.getString(4),r.getString(9),r.getString(10),!heads.isEmpty(),r.getString(12)),
                    company,run,t.source().caseRef().toString(),t.version());
        var exactCount=jdbc.queryForObject("""
            SELECT COUNT(*) FROM agent_hr_business_domain_items i
            WHERE i.original_run=? AND i.family='AGENT_RECOVERY_AND_OTHER_WORK' AND NOT(i.case_ref=? AND i.version_no=?)
            """,Integer.class,run,t.source().caseRef().toString(),t.version());
        if(!Integer.valueOf(rows.size()).equals(exactCount)||rows.size()>64)throw conflict();
        for(var stale:rows)if(stale.receipt()==null){
            var q=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,Domain.AGENT,
                    UUID.fromString(stale.ref()),stale.version(),stale.target(),stale.prepared(),clock.instant(),signer.id(),key);
            var proof=visibility.check(q);
            if(proof==null)throw conflict();
            proof.verify(q,marketing,clock.instant());
        }
        rows=rows.stream().filter(p->p.receipt()!=null).toList();
        if(rows.isEmpty()){if(!heads.isEmpty())throw conflict();return null;}
        if(heads.isEmpty()&&rows.size()!=1)throw conflict();
        var selected=heads.isEmpty()?rows:rows.stream().filter(p->p.ref().equals(heads.get(0).ref())&&p.version()==heads.get(0).version()).toList();
        if(selected.size()!=1)throw conflict();
        var p=selected.get(0);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.AGENT,UUID.fromString(p.ref()),p.version(),p.target(),
                p.receipt(),clock.instant(),signer.id(),key);
        var signed=visibility.check(q);
        if(signed==null)throw conflict();
        signed.verify(q,marketing,clock.instant());
        if(!exists("SELECT 1 FROM agent_hr_scope_admission WHERE kind='SUPERVISED_DRAFT' AND "+
                sameText("entry_id","?")+" AND actor_id=? AND company_id=? AND original_store=? AND CHAR_LENGTH(ingress_digest)=64",
                p.run(),Long.parseLong(p.actor()),company,p.shop()))throw conflict();
        return p;
    }
    void advance(Target t,AgentHrBusinessDomain.Row row,Prior prior) {
        // 已锁住真实原运行；旧案和旧原始请求记录一律不改。
        var here=t.source().caseRef().toString();
        if(prior!=null&&(!row.run().equals(prior.run())||!row.request().equals(prior.request())
                ||prior.receiver()!=t.source().outgoing()||prior.shop()!=t.originalStore()))throw conflict();
        if(prior!=null&&prior.explicit()){
            if(jdbc.update("""
                UPDATE agent_hr_current_member SET case_ref=?,version_no=?
                 WHERE original_run=? AND family=? AND case_ref=? AND version_no=?
                """,here,t.version(),row.run(),row.family().name(),prior.ref(),prior.version())!=1)throw conflict();
        }else if(jdbc.update("""
            INSERT INTO agent_hr_current_member(original_run,family,case_ref,version_no) VALUES(?,?,?,?)
            """,row.run(),row.family().name(),here,t.version())!=1)throw conflict();
    }
    boolean vacant(Target t){return closedExceptDrafts(t,List.of());}
    boolean closedExceptDraft(Target t,String chosenRun,String chosenRequest){
        return chosenRun==null?closedExceptDrafts(t,List.of()):closedExceptDrafts(t,List.of(new DraftKey(chosenRun,chosenRequest)));
    }
    boolean closedExceptDrafts(Target t,List<DraftKey> chosen){return closedExceptDrafts(t,chosen,lineage(t));}
    boolean closedExceptDrafts(Target t,List<DraftKey> chosen,Lineage scope){
        if(t==null||t.source().company()!=company||!TransactionSynchronizationManager.isActualTransactionActive())throw denied();
        if(chosen.stream().anyMatch(k->k.run()==null||k.request()==null)
            ||chosen.stream().map(DraftKey::run).distinct().count()!=chosen.size())return false;
        long actor=t.source().outgoing();String name=Long.toString(actor);long shop=t.originalStore();
        // 只从确切新写下的原店原件排除另店，老原件和没有归属的旁路保持未知。
        if(!chosen.stream().map(DraftKey::run).collect(java.util.stream.Collectors.toSet()).containsAll(scope.inherited().keySet()))return false;
        for(var d:chosen)if(!scope.inherited().containsKey(d.run())&&!exists("SELECT 1 FROM agent_hr_scope_admission WHERE kind='SUPERVISED_DRAFT' AND "+
            sameText("entry_id","?")+" AND actor_id=? AND company_id=? AND original_store=? AND CHAR_LENGTH(ingress_digest)=64",d.run(),actor,company,shop))return false;
        for(var k:Kind.values()){
            var args=new ArrayList<Object>(); args.add(name);
            var guards=new ArrayList<String>();
            if(k==Kind.SUPERVISED_DRAFT)for(var d:chosen){
                guards.add("("+sameText("n."+k.key,"?")+")");
                args.add(d.run());
            }
            if(k==Kind.SUPERVISED_DRAFT)for(var retired:scope.retired()){
                guards.add("("+sameText("n."+k.key,"?")+")");args.add(retired);
            }
            String prefix="SELECT 1 FROM "+k.table+" n WHERE n."+k.actor+"=?"+notAny(guards)+" AND NOT EXISTS ";
            String excluded="(SELECT 1 FROM agent_hr_scope_admission p WHERE p.kind=? AND "+sameText("p.entry_id","n."+k.key)
                    +" AND p.actor_id=? AND p.company_id=? AND p.original_store<>? AND CHAR_LENGTH(p.ingress_digest)=64)";
            args.addAll(List.of(k.name(),actor,company,shop));
            if(exists(prefix+excluded,args.toArray()))return false;
        }
        var links=List.of(
            new Related("agent_supervised_draft_command_origin","actor_id",Kind.SUPERVISED_DRAFT,"run_id"),
            new Related("agent_hr_draft_original_scope","actor_id",Kind.SUPERVISED_DRAFT,"run_id"),
            new Related("agent_supervised_publication_command","prepare_actor_id",Kind.SUPERVISED_PUBLICATION,"run_id"),
            new Related("agent_supervised_publication_click_origin","actor_id",Kind.SUPERVISED_PUBLICATION,"run_id"),
            new Related("agent_supervised_publication_login_origin","actor_id",Kind.SUPERVISED_PUBLICATION,"run_id"));
        for(var l:links){
            Kind k=l.kind();
            var args=new ArrayList<Object>();args.add(name);
            var guards=new ArrayList<String>();
            if(k==Kind.SUPERVISED_DRAFT)for(var d:chosen){
                // 同一 run 的另一次原命令不是这笔可接待办。NULL 或无来源行不得被 NOT 的三值逻辑丢弃。
                guards.add("(x."+l.ref()+" IS NOT NULL AND x.request_id IS NOT NULL AND "+
                    sameText("x."+l.ref(),"?")+" AND "+sameText("x.request_id","?")+")");
                args.add(d.run());args.add(d.request());
            }
            if(k==Kind.SUPERVISED_DRAFT)for(var retired:scope.retired()){
                guards.add("(x."+l.ref()+" IS NOT NULL AND "+sameText("x."+l.ref(),"?")+")");args.add(retired);
            }
            String sql="SELECT 1 FROM "+l.table()+" x WHERE x."+l.actorColumn()+"=?"+notAny(guards)+" AND NOT EXISTS ("
                +"SELECT 1 FROM "+k.table+" n JOIN agent_hr_scope_admission p ON p.kind=? AND "+sameText("p.entry_id","n."+k.key)
                +" WHERE "+sameText("n."+k.key,"x."+l.ref())+" AND n."+k.actor+"=? AND p.actor_id=? AND p.company_id=? AND p.original_store<>?"
                +" AND CHAR_LENGTH(p.ingress_digest)=64)";
            args.addAll(List.of(k.name(),name,actor,company,shop));
            if(exists(sql,args.toArray()))return false;
        }
        // 空不像完成：识别不了出处的孤儿、无主任务或旧接手待办阻断空证。
        return !exists("""
          SELECT 1 FROM agent_workflow_checkpoint c WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=c.task_id)
          UNION ALL SELECT 1 FROM agent_workflow_approval_claim a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.task_id)
          UNION ALL SELECT 1 FROM agent_task_artifact a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.task_id)
          UNION ALL SELECT 1 FROM agent_tool_invocation a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.run_id)
          UNION ALL SELECT 1 FROM agent_skill_snapshot a WHERE NOT EXISTS(SELECT 1 FROM agent_orchestration_run r WHERE r.run_id=a.run_id)
          UNION ALL SELECT 1 FROM agent_async_task WHERE user_id IS NULL
          UNION ALL SELECT 1 FROM agent_async_workflow WHERE user_id IS NULL
          UNION ALL SELECT 1 FROM agent_hr_publication_follow_up WHERE receiver_user=?
          UNION ALL SELECT 1 FROM agent_hr_business_domain_state d JOIN agent_hr_business_domain_items i
                   ON i.case_ref=d.case_ref AND i.version_no=d.version_no WHERE d.receiver_user=? AND i.family<>'AGENT_RECOVERY_AND_OTHER_WORK'
          """,actor,actor);
    }
    private static String notAny(List<String> exact){
        return exact.isEmpty()?"":" AND NOT ("+String.join(" OR ",exact)+")";
    }
    private record Related(String table,String actorColumn,Kind kind,String ref){}
    private boolean exists(String from,Object...args){
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS("+from+")",Boolean.class,args));
    }
    private List<Held> held(long actor,Long shop){
        var sql="""
           SELECT original_store,case_ref,version_no,target_digest,prepared_digest FROM agent_hr_scope_reservation
           WHERE actor_id=? AND company_id=?
           """+(shop==null?"":" AND original_store=?")+" ORDER BY original_store LIMIT 17 FOR UPDATE";
        var all=jdbc.query(sql,(r,n)->new Held(r.getLong(1),UUID.fromString(r.getString(2)),r.getLong(3),r.getString(4),r.getString(5)),
                shop==null?new Object[]{actor,company}:new Object[]{actor,company,shop});
        if(all.size()>16)throw conflict();
        return all;
    }
    private void release(long actor,Held h){
        var query=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,Domain.AGENT,h.ref(),
                h.version(),h.target(),h.receipt(),clock.instant(),signer.id(),key);
        var proof=visibility.check(query);
        if(proof==null)throw conflict();
        proof.verify(query,marketing,clock.instant());
        if(jdbc.update("""
           DELETE FROM agent_hr_scope_reservation WHERE actor_id=? AND company_id=? AND original_store=?
              AND case_ref=? AND version_no=? AND target_digest=? AND prepared_digest=?
           """,actor,company,h.store(),h.ref().toString(),h.version(),h.target(),h.receipt())!=1)throw conflict();
    }
    private Site creationSite(Kind kind,String id,long actor){
        if(kind!=Kind.SUPERVISED_DRAFT)return site(actor);
        var entry=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        if(entry==null)return site(actor);
        var ingress=entry.binding();var binding=entry.executionBinding();
        String name=Long.toString(actor),path="/agent/supervisor/marketing-draft-runs/"+id+"/commands";
        if(ingress==null||binding==null||!"gateway".equals(ingress.callerService())||!"agent-service".equals(ingress.audience())
                ||!"POST".equals(ingress.method())||!path.equals(ingress.originalPath())||!path.equals(ingress.targetPath())||!ingress.query().isEmpty())return null;
        entry.requireActor(name);entry.requireRunAssociation();
        var session=entry.session();var c=session.context();var initial=entry.response().context();
        if(!name.equals(initial.actorId())||!name.equals(binding.actorId())||!id.equals(c.runId())||!id.equals(binding.runId())
                ||!Objects.equals(c.sessionId(),binding.sessionId())||!c.requestId().equals(binding.requestId())
                ||!c.businessIdentities().equals(initial.businessIdentities())||c.permissionRevision()!=initial.permissionRevision()||c.credentialEpoch()!=initial.credentialEpoch())throw denied();
        if(!Long.valueOf(company).equals(c.companyId())||c.orgStoreId()==null||c.orgStoreId()<=0||c.departmentId()!=null
                ||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsBoundVerified(entry.response(),c,session.snapshot())||c.businessIdentities().get("BROKER")==null)return null;
        session.requirePermission(SupervisedDraftCoordinator.WRITE);
        // Agent 的 HTTP 验签作用域独立于普通 Auth 作用域；原网关入站和本次真实执行均入摘要，不能补写旧流程。
        return new Site(c.orgStoreId(),HrHandoffCompletionEvidence.digest(AuthzCanonicalHash.signedResponseHash(entry.response())
                +"\n"+AuthzCanonicalHash.requestBindingHash(ingress)+"\n"+AuthzCanonicalHash.signedContextHash(c)));
    }
    Site site(long actor){
        if(!AuthzRequestScope.present())return null;
        var auth=AuthzRequestScope.requireCurrent(); var c=auth.context();
        if(AuthzRequestScope.actorId()!=actor)throw denied();
        if(!Long.valueOf(company).equals(c.companyId())||c.orgStoreId()==null||c.orgStoreId()<=0||c.departmentId()!=null
                ||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth)||c.businessIdentities().get("BROKER")==null)return null;
        try {
            var original=AuthzRequestScope.requireOriginalIngress().binding();
            // 只承认实际 Agent 用户入站；异步复用/内部消息不能为旧 work 补认原店。
            if(!"gateway".equals(original.callerService())||!"agent-service".equals(original.audience())||!"POST".equals(original.method()))return null;
            return new Site(c.orgStoreId(),HrHandoffCompletionEvidence.digest(AuthzCanonicalHash.signedResponseHash(auth)
                    +"\n"+AuthzCanonicalHash.requestBindingHash(original)));
        } catch(AuthzException e) { if(e.code()==AuthzErrorCode.PERMISSION_DENIED)return null;throw e; }
    }
    private List<String> nativeOwner(Kind k,String id){
        return jdbc.queryForList("SELECT "+k.actor+" FROM "+k.table+" WHERE "+sameText(k.key,"?"),String.class,id);
    }
    private String sameText(String a,String b){
        // 原生表使用不同字符集/排序规则；只认逐字节同一业务键，不允许折叠异大小写。
        String t=mysql?" AS BINARY)":" AS VARBINARY(512))";
        return "CAST("+a+t+"=CAST("+b+t;
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
