package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 同一正式交接的技术页占位/回执。实际域适配器仍负责原事务锁、逐项真实来源和现行原资源围栏；不提供普通业务入口。 */
public final class HrHandoffLocalPartialPreparation {
    public record Resource(String kind,String key) implements Comparable<Resource>{
        public Resource{
            if(kind==null||!kind.matches("[A-Z][A-Z0-9_]{0,31}")||key==null||!key.matches("[A-Za-z0-9._:/-]{1,128}"))throw conflict();
        }
        @Override public int compareTo(Resource other){int n=kind.compareTo(other.kind);return n==0?key.compareTo(other.key):n;}
    }
    public interface NativePage {
        void lock(Target t);
        void requireOldScope(Target t);
        void validate(Target t,HrHandoffLocalSourceIndex.Page actual);

        List<Resource> resources(HrHandoffLocalSourceIndex.Member member);
        void requireOldResource(Resource resource);
        default void requireOldResource(Target target,Resource resource){requireOldResource(resource);}
    }
    public interface NativeCommitted {
        default void lock(Target t,HrHandoffLocalSourceIndex.Page original,Runnable nativeLock){nativeLock.run();}
        List<HrHandoffCommittedPageJournal.ItemEffect> apply(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page original);
        void complete(HrHandoffCommittedPageRpc.Command q,String effect);
        // 仅既有权威域完成父票及中央COMPLETE可释放实际原资源。
        void requireComplete(Target t,String effect);
    }
    public record Receipt(String partialRef,String pageDigest,String receipt,int count,boolean pagesSealed){}
    private record Scope(Target target,UUID request,String command,String approval,UUID attempt,UUID capture,String source,long broker,
                         String ref,int family,int offset,String status){}
    private record Key(String ref,long version){}
    private final JdbcTemplate jdbc;private final Domain domain;private final long company;
    private final HrHandoffFinalPageJournal finalJournal;
    private NativeCommitted nativeCommitted;private HrHandoffCommittedPageJournal committedJournal;
    private final Pin market,auth,local;private final PrivateKey signer;private final HrHandoffCommandStateRpc central;
    private final HrHandoffLocalSourceIndex index;private final NativePage nativePage;private final Clock clock;private final TransactionTemplate tx;
    private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    public HrHandoffLocalPartialPreparation(JdbcTemplate jdbc,Domain domain,long company,Pin market,Pin auth,Pin local,PrivateKey signer,
                                            HrHandoffCommandStateRpc central,HrHandoffLocalSourceIndex index,NativePage nativePage,Clock clock){
        if(domain==null||domain==Domain.CUSTOMER||company<=0||market==null||auth==null||local==null
                ||market.key().equals(auth.key())||market.key().equals(local.key())||auth.key().equals(local.key()))throw conflict();
        this.jdbc=Objects.requireNonNull(jdbc);this.domain=domain;this.company=company;this.market=market;this.auth=auth;this.local=local;
        this.signer=Objects.requireNonNull(signer);this.central=Objects.requireNonNull(central);this.index=Objects.requireNonNull(index);
        this.nativePage=Objects.requireNonNull(nativePage);this.clock=Objects.requireNonNull(clock);
        finalJournal=new HrHandoffFinalPageJournal(jdbc,domain,market,auth,clock);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    public HrHandoffCommittedPageRpc bindCommitted(NativeCommitted actual){
        if(nativeCommitted!=null)throw conflict();nativeCommitted=Objects.requireNonNull(actual);
        committedJournal=new HrHandoffCommittedPageJournal(jdbc,domain,finalJournal);
        return new HrHandoffCommittedPageHandler(domain,market,auth,local,signer,clock,central,this::committedPage,this::committedPage);
    }
    private HrHandoffCommittedPageHandler.LocalResult committedPage(HrHandoffCommittedPageRpc.Command q,Runnable current){
        current.run();
        var capture=tx.execute(st->{var s=scope(key(q.target()));requireCommittedScope(q,s);return s.capture();});
        var page=index.page(q.target(),capture,q.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(page.coverage())||q.page().total()!=page.total()
                ||!q.page().items().equals(page.members().stream().map(HrHandoffLocalSourceIndex.Member::item).toList()))throw conflict();
        return tx.execute(st->{
            current.run();var t=q.target();if(q.mode()==HrHandoffCommittedPageRpc.Mode.APPLY)nativeCommitted.lock(t,page,()->nativePage.lock(t));
            var s=scope(key(t));requireCommittedScope(q,s);
            var resources=new TreeSet<Resource>();
            for(var m:page.members()){
                var a=nativePage.resources(m);if(a==null||a.isEmpty()||a.size()>8)throw conflict();resources.addAll(a);
            }
            var exact=receipt(s,q.page(),page.members(),resources);
            var prior=existing(t,s,q.page(),page.members(),resources,exact,false);
            if(prior==null||!prior.receipt().equals(finalJournal.requireCommitted(q)))throw conflict();
            return committedJournal.page(q,current,()->{
                if(!"PAGES_SEALED".equals(s.status())||existing(t,s,q.page(),page.members(),resources,exact)==null)throw conflict();
                return nativeCommitted.apply(q,page);
            },effect->nativeCommitted.complete(q,effect));
        });
    }
    private void requireCommittedScope(HrHandoffCommittedPageRpc.Command q,Scope s){
        if(s==null||!Set.of("PAGES_SEALED","RELEASED").contains(s.status())||!s.target().equals(q.target())
                ||!s.request().equals(q.reviewed().request())||!s.command().equals(q.originalCommand())||!s.approval().equals(q.approval())
                ||!s.source().equals(q.source())||!s.ref().equals(q.partialRef())||s.broker()!=q.activation().recipientBroker())throw conflict();
    }
    public Receipt prepare(HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply permit){
        if(q==null||permit==null||q.target().source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        Runnable current=()->permit.verify(q,domain,market,auth,clock.instant());current.run();
        var page=index.page(q.target(),permit.capture(),permit.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(page.coverage())||q.page().total()!=page.total()
                ||!q.page().items().equals(page.members().stream().map(HrHandoffLocalSourceIndex.Member::item).toList()))throw conflict();
        return Objects.requireNonNull(tx.execute(st->{
            current.run();var t=q.target();nativePage.lock(t);
            // 仅本域既有实际来源类型的资源定位；不会从协调方请求内接受裸业务资源或任意表名。
            var resources=new TreeSet<Resource>();
            for(var m:page.members()){var actual=nativePage.resources(m);if(actual==null||actual.isEmpty()||actual.size()>8)throw conflict();resources.addAll(actual);}
            var scope=scope(key(t));
            if(scope==null){
                if(q.page().family().ordinal()!=first()||q.page().from()!=0)throw conflict();
                nativePage.requireOldScope(t);allowScope(t.source().outgoing(),t.originalStore());
                var ref=reference(t,q.originalRequest(),q.command(),q.approval(),q.attempt(),permit.capture(),permit.source(),permit.recipientBroker());
                scope=new Scope(t,q.originalRequest(),q.command(),q.approval(),q.attempt(),permit.capture(),permit.source(),permit.recipientBroker(),ref,first(),0,"PREPARING");
                one("""
                    INSERT INTO hr_local_partial_scope(case_ref,version_no,domain_name,target_digest,target_evidence,user_request,command_digest,
                      approved_digest,attempt_id,capture_id,source_digest,outgoing_id,original_store,recipient_broker,recipient_id,partial_ref,next_family,next_offset,status,active_slot)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,'PREPARING',1)
                    """,key(t).ref(),t.version(),domain.name(),t.binding(),encode(t),scope.request().toString(),scope.command(),scope.approval(),
                        scope.attempt().toString(),scope.capture().toString(),scope.source(),t.source().outgoing(),t.originalStore(),scope.broker(),t.source().receiver(),ref,first());
            }
            if(!matching(scope,q,permit)||scope.status().equals("RELEASED"))throw conflict();
            String exact=receipt(scope,q.page(),page.members(),resources);
            var old=existing(t,scope,q.page(),page.members(),resources,exact);
            if(old!=null){current.run();return old;}
            if(!scope.status().equals("PREPARING")||scope.family()!=q.page().family().ordinal()||scope.offset()!=q.page().from())throw conflict();
            nativePage.validate(t,page);
            one("INSERT INTO hr_local_partial_page(case_ref,version_no,family_no,page_offset,page_digest,receipt_id,item_count) VALUES(?,?,?,?,?,?,?)",
                    key(t).ref(),t.version(),q.page().family().ordinal(),q.page().from(),q.page().digest(),exact,page.members().size());
            for(var m:page.members())one("INSERT INTO hr_local_partial_member(case_ref,version_no,family_no,page_offset,item_ref,member_evidence) VALUES(?,?,?,?,?,?)",
                    key(t).ref(),t.version(),q.page().family().ordinal(),q.page().from(),m.item().opaqueRef(),encode(m));
            for(var r:resources){
                var active=held(r);
                if(!active.equals(List.of(key(t)))){
                    nativePage.requireOldResource(t,r);allowResource(r);
                    one("INSERT INTO hr_local_partial_resource(case_ref,version_no,resource_kind,resource_key,active_slot) VALUES(?,?,?,?,1)",
                            key(t).ref(),t.version(),r.kind(),r.key());
                }
                one("INSERT INTO hr_local_partial_page_resource(case_ref,version_no,family_no,page_offset,resource_kind,resource_key) VALUES(?,?,?,?,?,?)",
                        key(t).ref(),t.version(),q.page().family().ordinal(),q.page().from(),r.kind(),r.key());
            }
            int family=q.page().last()?q.page().family().ordinal()+1:q.page().family().ordinal();
            int offset=q.page().last()?0:Math.addExact(q.page().from(),page.members().size());boolean end=family==end();
            one("""
                 UPDATE hr_local_partial_scope SET next_family=?,next_offset=?,status=?
                 WHERE case_ref=? AND version_no=? AND status='PREPARING' AND next_family=? AND next_offset=? AND active_slot=1
                 """,family,offset,end?"PAGES_SEALED":"PREPARING",key(t).ref(),t.version(),scope.family(),scope.offset());
            current.run();return new Receipt(scope.ref(),q.page().digest(),exact,page.members().size(),end);
        }));
    }
    /** 仅同一当前获准原页的权威观察；不创建占位，也不调用可能写入的业务适配器。 */
    public Receipt observe(HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply permit){
        if(q==null||permit==null||q.target().source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        Runnable current=()->permit.verify(q,domain,market,auth,clock.instant());current.run();
        var page=index.page(q.target(),permit.capture(),permit.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(page.coverage())||q.page().total()!=page.total()
                ||!q.page().items().equals(page.members().stream().map(HrHandoffLocalSourceIndex.Member::item).toList()))throw conflict();
        return tx.execute(st->{
            current.run();var t=q.target();var s=scope(key(t));
            if(s==null){
                if(q.page().family().ordinal()!=first()||q.page().from()!=0)throw conflict();
                current.run();return null;
            }
            if(!matching(s,q,permit)||"RELEASED".equals(s.status()))throw conflict();
            var resources=new TreeSet<Resource>();
            for(var m:page.members()){
                var mapped=nativePage.resources(m);
                if(mapped==null||mapped.isEmpty()||mapped.size()>8)throw conflict();
                resources.addAll(mapped);
            }
            var old=existing(t,s,q.page(),page.members(),resources,receipt(s,q.page(),page.members(),resources));
            if(old==null&&(!"PREPARING".equals(s.status())||s.family()!=q.page().family().ordinal()||s.offset()!=q.page().from()))throw conflict();
            current.run();return old;
        });
    }
    public HrHandoffFinalPageJournal.Result finalizePage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p){
        return finalPage(q,p,true);
    }
    public HrHandoffFinalPageJournal.Result observeFinalPage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p){
        return finalPage(q,p,false);
    }
    private HrHandoffFinalPageJournal.Result finalPage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply permit,boolean write){
        if(q==null||permit==null||q.target().source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        Runnable current=()->permit.verify(q,domain,market,auth,clock.instant());current.run();
        var old=index.page(q.target(),permit.preparedCapture(),permit.source(),q.page().family(),q.page().from(),current);
        var finalPage=index.page(q.target(),permit.finalCapture(),permit.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(finalPage.coverage())||q.page().total()!=finalPage.total()
                ||!q.page().items().equals(finalPage.members().stream().map(HrHandoffLocalSourceIndex.Member::item).toList())
                ||!old.coverage().equals(finalPage.coverage())||old.total()!=finalPage.total()||!old.members().equals(finalPage.members()))throw conflict();
        var result=tx.execute(st->{
            current.run();var t=q.target();if(write)nativePage.lock(t);var s=scope(key(t));
            if(s==null||!"PAGES_SEALED".equals(s.status())||!s.target().equals(t)||!s.request().equals(q.originalRequest())||!s.command().equals(q.command())
                    ||!s.approval().equals(q.approval())||!s.attempt().equals(q.preparedAttempt())||!s.capture().equals(permit.preparedCapture())
                    ||!s.source().equals(permit.source())||s.broker()!=permit.recipientBroker()||!s.ref().equals(q.partialRef()))throw conflict();
            var resources=new TreeSet<Resource>();
            for(var m:finalPage.members()){
                var a=nativePage.resources(m);if(a==null||a.isEmpty()||a.size()>8)throw conflict();resources.addAll(a);
            }
            var prior=existing(t,s,q.page(),finalPage.members(),resources,receipt(s,q.page(),finalPage.members(),resources));
            if(prior==null)throw conflict();
            // 最终页仍在本域实际旧锁和现行短证中逐项核真实当前来源，旧页已准备不等于当前仍有效。
            if(!write)return finalJournal.observe(q,permit,prior.receipt());
            nativePage.validate(t,finalPage);current.run();
            return finalJournal.append(q,permit,prior.receipt());
        });
        if(write&&result==null)throw conflict();
        return result;
    }
    private Receipt existing(Target t,Scope scope,HrHandoffBatchPlan.Page p,List<HrHandoffLocalSourceIndex.Member> members,Set<Resource> resources,String expected){
        return existing(t,scope,p,members,resources,expected,true);
    }
    private Receipt existing(Target t,Scope scope,HrHandoffBatchPlan.Page p,List<HrHandoffLocalSourceIndex.Member> members,Set<Resource> resources,String expected,boolean active){
        var rows=jdbc.query("SELECT page_digest,receipt_id,item_count FROM hr_local_partial_page WHERE case_ref=? AND version_no=? AND family_no=? AND page_offset=? FOR UPDATE",
                (r,n)->new Receipt(scope.ref(),r.getString(1),r.getString(2),r.getInt(3),p.last()&&p.family().ordinal()+1==end()),key(t).ref(),t.version(),p.family().ordinal(),p.from());
        if(rows.isEmpty())return null;if(rows.size()!=1)throw conflict();
        var old=rows.get(0);if(!old.pageDigest().equals(p.digest())||!old.receipt().equals(expected)||old.count()!=members.size())throw conflict();
        var local=jdbc.query("SELECT member_evidence FROM hr_local_partial_member WHERE case_ref=? AND version_no=? AND family_no=? AND page_offset=? ORDER BY item_ref",
                (r,n)->decode(r.getString(1),HrHandoffLocalSourceIndex.Member.class),key(t).ref(),t.version(),p.family().ordinal(),p.from());
        var held=jdbc.query("""
             SELECT x.resource_kind,x.resource_key FROM hr_local_partial_page_resource x JOIN hr_local_partial_resource h
              ON h.case_ref=x.case_ref AND h.version_no=x.version_no AND h.resource_kind=x.resource_kind AND h.resource_key=x.resource_key
             WHERE x.case_ref=? AND x.version_no=? AND x.family_no=? AND x.page_offset=?
             """+(active?" AND h.active_slot=1":"")+" ORDER BY x.resource_kind,x.resource_key",(r,n)->new Resource(r.getString(1),r.getString(2)),key(t).ref(),t.version(),p.family().ordinal(),p.from());
        if(!members.equals(local)||!List.copyOf(resources).equals(held))throw conflict();return old;
    }
    // 仅现行域原普通业务同锁事务调用；已提交原案不得用此释放，原历史一行不删。
    public void allowScope(long actor,Long store){
        locked();
        var rows=jdbc.query("SELECT case_ref,version_no FROM hr_local_partial_scope WHERE outgoing_id=? AND (? IS NULL OR original_store=?) AND active_slot=1 ORDER BY original_store LIMIT 17 FOR UPDATE",
                (r,n)->new Key(r.getString(1),r.getLong(2)),actor,store,store);
        if(rows.size()>16)throw conflict(); // 现行原每人店级活动围栏上限；与交接单业务项总数无关。
        for(var k:rows){release(scope(k));one("UPDATE hr_local_partial_scope SET status='RELEASED',active_slot=NULL WHERE case_ref=? AND version_no=? AND active_slot=1",k.ref(),k.version());}
    }
    public void allowIncomingHandoff(long actor,long store){
        locked();
        // 必须由各域原同两actor事务锁内调用；新出库不允许漏掉本店仍在真实转入中的职责。
        var rows=jdbc.query("SELECT case_ref,version_no FROM hr_local_partial_scope WHERE recipient_id=? AND original_store=? AND active_slot=1 ORDER BY case_ref,version_no FOR UPDATE",
                (r,n)->new Key(r.getString(1),r.getLong(2)),actor,store);
        for(var k:rows){var s=scope(k);if(s==null||s.target().source().receiver()!=actor||s.target().originalStore()!=store)throw conflict();
            release(s);one("UPDATE hr_local_partial_scope SET status='RELEASED',active_slot=NULL WHERE case_ref=? AND version_no=? AND active_slot=1",k.ref(),k.version());}
    }
    public void allowResource(Resource resource){
        locked();var all=held(resource);if(all.isEmpty())return;if(all.size()!=1)throw conflict();
        var k=all.get(0);release(scope(k));
        one("UPDATE hr_local_partial_resource SET active_slot=NULL WHERE case_ref=? AND version_no=? AND resource_kind=? AND resource_key=? AND active_slot=1",
                k.ref(),k.version(),resource.kind(),resource.key());
    }
    private List<Key> held(Resource r){return jdbc.query("SELECT case_ref,version_no FROM hr_local_partial_resource WHERE resource_kind=? AND resource_key=? AND active_slot=1 FOR UPDATE",
            (rs,n)->new Key(rs.getString(1),rs.getLong(2)),r.kind(),r.key());}
    private void release(Scope s){
        if(s==null)throw conflict();
        if(nativeCommitted!=null){
            var complete=jdbc.queryForList("SELECT effect_receipt FROM hr_committed_scope WHERE case_ref=? AND version_no=? AND target_digest=? AND partial_ref=? AND effect_receipt IS NOT NULL",
                    String.class,key(s.target()).ref(),s.target().version(),s.target().binding(),s.ref());
            if(complete.size()>1)throw conflict();
            if(complete.size()==1){nativeCommitted.requireComplete(s.target(),complete.get(0));return;}
        }
        var q=HrHandoffCommandStateRpc.Query.sign(s.target(),s.request(),s.command(),HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL,
                domain,s.ref(),clock.instant(),local.id(),signer);
        var reply=central.state(q);if(reply==null)throw conflict();reply.verify(q,market,clock.instant());
    }
    private Scope scope(Key k){
        var rows=jdbc.query("""
             SELECT domain_name,target_digest,target_evidence,user_request,command_digest,approved_digest,attempt_id,capture_id,source_digest,
                    outgoing_id,original_store,recipient_broker,partial_ref,next_family,next_offset,status,active_slot,recipient_id
             FROM hr_local_partial_scope WHERE case_ref=? AND version_no=? FOR UPDATE
             """,(r,n)->{
            var t=decode(r.getString(3),Target.class);
            var s=new Scope(t,UUID.fromString(r.getString(4)),r.getString(5),r.getString(6),UUID.fromString(r.getString(7)),UUID.fromString(r.getString(8)),
                    r.getString(9),r.getLong(12),r.getString(13),r.getInt(14),r.getInt(15),r.getString(16));
            if(!domain.name().equals(r.getString(1))||!t.binding().equals(r.getString(2))||!key(t).equals(k)||t.source().company()!=company
                    ||t.source().outgoing()!=r.getLong(10)||t.originalStore()!=r.getLong(11)||t.source().receiver()!=r.getLong(18)
                    ||!s.ref().equals(reference(t,s.request(),s.command(),s.approval(),s.attempt(),s.capture(),s.source(),s.broker()))
                    ||(s.status().equals("RELEASED")!=(r.getObject(17)==null)))throw conflict();
            return s;
        },k.ref(),k.version());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private String reference(Target t,UUID r,String c,String a,UUID attempt,UUID capture,String src,long broker){
        return digest("hr-local-partial-scope:v1\n"+domain.name()+"\n"+t.binding()+"\n"+r+"\n"+c+"\n"+a+"\n"+attempt+"\n"+capture+"\n"+src+"\n"+broker);
    }
    private String receipt(Scope s,HrHandoffBatchPlan.Page p,List<HrHandoffLocalSourceIndex.Member> members,Set<Resource> resources){
        return digest("hr-local-partial-page:v1\n"+s.ref()+"\n"+p.digest()+"\n"+encode(members)+"\n"+encode(resources));
    }
    private static boolean matching(Scope s,HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply p){
        return s.target().equals(q.target())&&s.request().equals(q.originalRequest())&&s.command().equals(q.command())&&s.approval().equals(q.approval())
                &&s.attempt().equals(q.attempt())&&s.capture().equals(p.capture())&&s.source().equals(p.source())&&s.broker()==p.recipientBroker();
    }
    private int first(){return Arrays.stream(Family.values()).filter(f->f.domain()==domain).mapToInt(Family::ordinal).min().orElseThrow();}
    private int end(){return Arrays.stream(Family.values()).filter(f->f.domain()==domain).mapToInt(Family::ordinal).max().orElseThrow()+1;}
    private static Key key(Target t){return new Key(t.source().caseRef().toString(),t.version());}
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}}
    private <T>T decode(String value,Class<T> type){try{return json.readValue(value,type);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}}
    private void locked(){if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw conflict();}
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
