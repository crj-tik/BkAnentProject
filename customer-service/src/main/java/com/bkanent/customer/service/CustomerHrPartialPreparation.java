package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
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

/** 现有Customer实际数据库锁和原身份来源之上的逐页无效果准备。任何页回执都不是整域准备或业务生效。 */
final class CustomerHrPartialPreparation {
    record Receipt(String partialRef,String pageDigest,String receipt,int count,boolean pagesSealed){}
    private record Scope(Target target,UUID request,String command,String approval,UUID attempt,UUID capture,
                         String source,long broker,String ref,int nextFamily,int nextOffset,String state){}
    private final JdbcTemplate jdbc;
    private final HrHandoffDomainPreparePageRpc port;
    private final HrHandoffDomainFinalPageRpc finalPort;
    private final HrHandoffFinalPageJournal finalJournal;
    private final long company;
    private final Pin marketing,auth,customer;
    private final PrivateKey domainKey;
    private final HrHandoffCommandStateRpc central;
    private final CustomerHrSnapshotArchive archive;
    private final HrHandoffCustomerOriginReader reader;
    private final CustomerHrCaseAdmission admission;
    private final CustomerHrCaseBusinessFence fence;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    CustomerHrPartialPreparation(JdbcTemplate jdbc,long company,Pin marketing,Pin auth,Pin customer,PrivateKey domainKey,
                                 HrHandoffCommandStateRpc central,CustomerHrSnapshotArchive archive,HrHandoffCustomerOriginReader reader,
                                 CustomerHrCaseAdmission admission,CustomerHrCaseBusinessFence fence,Clock clock){
        this.jdbc=Objects.requireNonNull(jdbc);this.company=company;
        this.marketing=Objects.requireNonNull(marketing);this.auth=Objects.requireNonNull(auth);
        this.customer=Objects.requireNonNull(customer);this.domainKey=Objects.requireNonNull(domainKey);
        this.central=Objects.requireNonNull(central);this.archive=Objects.requireNonNull(archive);this.reader=Objects.requireNonNull(reader);
        this.admission=Objects.requireNonNull(admission);this.fence=Objects.requireNonNull(fence);this.clock=Objects.requireNonNull(clock);
        if(company<=0||Set.of(marketing.key(),auth.key(),customer.key()).size()!=3||fence.nativeAdmission()!=admission)throw conflict();
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
        admission.bindPartial(this);fence.bindPartial(this);
        finalJournal=new HrHandoffFinalPageJournal(jdbc,Domain.CUSTOMER,marketing,auth,clock);
        port=new HrHandoffDomainPreparePageHandler(Domain.CUSTOMER,marketing,auth,customer,domainKey,clock,
                (q,p)->local(observe(q,p)),(q,p)->local(prepare(q,p)));
        finalPort=new HrHandoffDomainFinalPageHandler(Domain.CUSTOMER,marketing,auth,customer,domainKey,clock,this::observeFinalPage,this::finalizePage);
    }
    HrHandoffDomainPreparePageRpc port(){return port;}
    HrHandoffDomainFinalPageRpc finalPort(){return finalPort;}
    private static HrHandoffDomainPreparePageHandler.LocalReceipt local(Receipt r){
        return r==null?null:new HrHandoffDomainPreparePageHandler.LocalReceipt(r.partialRef(),r.receipt(),r.count(),r.pagesSealed());
    }
    Receipt prepare(HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply permit){
        if(q==null||permit==null||q.target().source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        Runnable current=()->permit.verify(q,Domain.CUSTOMER,marketing,auth,clock.instant());current.run();
        // 原物理索引仍要独立核真实源历史签名，短准备票不能伪造本域源页或隐去原件。
        var page=archive.page(q.target(),permit.capture(),permit.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(page.coverage())||q.page().total()!=page.total()
                ||!q.page().items().equals(page.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::item).toList()))throw conflict();
        return Objects.requireNonNull(tx.execute(status->{
            current.run();var t=q.target();admission.start(t);admission.checkReceiver(t);
            var known=scope(t);
            if(known==null){
                if(q.page().family()!=first()||q.page().from()!=0)throw conflict();
                admission.requireOldOutgoingAvailable(t);
                allowScope(t.source().outgoing(),t.originalStore());
                var made=new Scope(t,q.originalRequest(),q.command(),q.approval(),q.attempt(),permit.capture(),permit.source(),
                        permit.recipientBroker(),reference(t,q.originalRequest(),q.command(),q.approval(),q.attempt(),permit.capture(),permit.source(),permit.recipientBroker()),
                        first().ordinal(),0,"PREPARING");
                one("""
                    INSERT INTO customer_hr_partial_prepare_scope(case_ref,version_no,target_digest,target_evidence,user_request,
                     command_digest,approved_digest,attempt_id,capture_id,source_digest,outgoing_id,original_store,recipient_broker,recipient_id,
                     partial_ref,next_family,next_offset,status,active_slot) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,'PREPARING',1)
                    """,ref(t),t.version(),t.binding(),encode(t),made.request().toString(),made.command(),made.approval(),made.attempt().toString(),
                        made.capture().toString(),made.source(),t.source().outgoing(),t.originalStore(),made.broker(),t.source().receiver(),made.ref(),made.nextFamily());
                known=made;
            }
            if(!matching(known,q,permit)||"RELEASED".equals(known.state()))throw conflict();
            var old=pageReceipt(t,known,q.page(),page.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::row).toList());
            if(old!=null){current.run();return old;}
            if(!"PREPARING".equals(known.state())||known.nextFamily()!=q.page().family().ordinal()||known.nextOffset()!=q.page().from())throw conflict();
            // 原实际页中的原项目/档案/问询均在现有SERIALIZABLE事务按真实生命周期与版本锁校验。
            if(!page.members().isEmpty())reader.validateSnapshotPage(t,page);
            else if(page.total()!=0)throw conflict(); // 真实历史空族仍占一页；最终当前全根须独立重核空族。
            var rows=page.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::row)
                    .sorted(Comparator.comparing(CustomerHrResponsibilityCas.LocalItem::kind).thenComparingLong(CustomerHrResponsibilityCas.LocalItem::id)).toList();
            String receipt=digest("customer-hr-prepare-page:v1\n"+known.ref()+"\n"+q.page().digest()+"\n"
                    +String.join("\n",rows.stream().map(CustomerHrPartialPreparation::relation).toList()));
            one("INSERT INTO customer_hr_partial_prepare_page(case_ref,version_no,family_no,page_offset,page_digest,receipt_id,item_count) VALUES(?,?,?,?,?,?,?)",
                    ref(t),t.version(),q.page().family().ordinal(),q.page().from(),q.page().digest(),receipt,rows.size());
            var oldProofs=new HashMap<String,CustomerHrCaseBusinessFence.ReleaseProof>();
            for(var kind:CustomerHrResponsibilityCas.Kind.values()){
                var same=rows.stream().filter(i->i.kind()==kind).toList();if(same.isEmpty())continue;
                if(kind==CustomerHrResponsibilityCas.Kind.PROJECT)for(var i:same)fence.releaseReservationIfSafe(kind.name(),i.id(),oldProofs);
                else fence.releaseReservationPageIfSafe(kind.name(),same.stream().map(CustomerHrResponsibilityCas.LocalItem::id).toList(),oldProofs);
                var args=same.stream().map(i->new Object[]{ref(t),t.version(),q.page().family().ordinal(),q.page().from(),i.kind().name(),i.id(),
                        i.profile(),i.oldBroker(),i.profileIdentityRevision(),i.itemVersion()}).toList();
                int[] counts=jdbc.batchUpdate("""
                    INSERT INTO customer_hr_partial_prepare_item(case_ref,version_no,family_no,page_offset,resource_kind,resource_id,
                        profile_id,old_broker,profile_identity_revision,item_version,active_slot) VALUES(?,?,?,?,?,?,?,?,?,?,1)
                    """,args);
                if(counts.length!=args.size()||Arrays.stream(counts).anyMatch(i->i!=1))throw conflict();
            }
            int family=q.page().last()?q.page().family().ordinal()+1:q.page().family().ordinal();
            int offset=q.page().last()?0:Math.addExact(q.page().from(),rows.size());
            boolean end=family>=Family.values().length||Family.values()[family].domain()!=Domain.CUSTOMER;
            one("""
                  UPDATE customer_hr_partial_prepare_scope SET next_family=?,next_offset=?,status=?
                  WHERE case_ref=? AND version_no=? AND status='PREPARING' AND next_family=? AND next_offset=? AND active_slot=1
                  """,family,offset,end?"PAGES_SEALED":"PREPARING",ref(t),t.version(),known.nextFamily(),known.nextOffset());
            current.run();return new Receipt(known.ref(),q.page().digest(),receipt,rows.size(),end);
        }));
    }
    /** 同一已获准原页只读回执；未受理必须确证实际原游标，不创建或重发任何准备。 */
    Receipt observe(HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply permit){
        if(q==null||permit==null||q.target().source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        Runnable current=()->permit.verify(q,Domain.CUSTOMER,marketing,auth,clock.instant());current.run();
        var page=archive.page(q.target(),permit.capture(),permit.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(page.coverage())||q.page().total()!=page.total()
                ||!q.page().items().equals(page.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::item).toList()))throw conflict();
        return tx.execute(st->{
            current.run();var t=q.target();var s=scope(t);
            if(s==null){
                if(q.page().family()!=first()||q.page().from()!=0)throw conflict();
                current.run();return null;
            }
            if(!matching(s,q,permit)||"RELEASED".equals(s.state()))throw conflict();
            var old=pageReceipt(t,s,q.page(),page.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::row).toList());
            if(old==null&&(!"PREPARING".equals(s.state())||s.nextFamily()!=q.page().family().ordinal()||s.nextOffset()!=q.page().from()))throw conflict();
            current.run();return old;
        });
    }
    HrHandoffFinalPageJournal.Result finalizePage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p){
        return finalPage(q,p,true);
    }
    HrHandoffFinalPageJournal.Result observeFinalPage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p){
        return finalPage(q,p,false);
    }
    private HrHandoffFinalPageJournal.Result finalPage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply permit,boolean write){
        if(q==null||permit==null||q.target().source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        Runnable current=()->permit.verify(q,Domain.CUSTOMER,marketing,auth,clock.instant());current.run();
        var local=archive.page(q.target(),permit.preparedCapture(),permit.source(),q.page().family(),q.page().from(),current);
        var latest=archive.page(q.target(),permit.finalCapture(),permit.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(latest.coverage())||q.page().total()!=latest.total()
                ||!q.page().items().equals(latest.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::item).toList())
                ||!local.coverage().equals(latest.coverage())||local.total()!=latest.total()||!local.members().equals(latest.members()))throw conflict();
        var result=tx.execute(st->{
            current.run();var t=q.target();if(write){admission.start(t);admission.checkReceiver(t);}var s=scope(t);
            if(s==null||!"PAGES_SEALED".equals(s.state())||!s.target().equals(t)||!s.request().equals(q.originalRequest())||!s.command().equals(q.command())
                    ||!s.approval().equals(q.approval())||!s.attempt().equals(q.preparedAttempt())||!s.capture().equals(permit.preparedCapture())
                    ||!s.source().equals(permit.source())||s.broker()!=permit.recipientBroker()||!s.ref().equals(q.partialRef()))throw conflict();
            var prior=pageReceipt(t,s,q.page(),latest.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::row).toList());
            if(prior==null)throw conflict();
            if(!write)return finalJournal.observe(q,permit,prior.receipt());
            if(!latest.members().isEmpty())reader.validateSnapshotPage(t,latest);else if(latest.total()!=0)throw conflict();
            current.run();return finalJournal.append(q,permit,prior.receipt());
        });
        if(write&&result==null)throw conflict();
        return result;
    }
    CustomerHrSnapshotArchive.Page committedArchive(HrHandoffCommittedPageRpc.Command q,Runnable current){
        current.run();
        var capture=tx.execute(st->{var s=scope(q.target());requireCommittedScope(q,s);return s.capture();});
        var exact=archive.page(q.target(),capture,q.source(),q.page().family(),q.page().from(),current);
        if(!q.page().coverageRevision().equals(exact.coverage())||q.page().total()!=exact.total()
                ||!q.page().items().equals(exact.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::item).toList()))throw conflict();
        return exact;
    }
    void lockCommitted(HrHandoffCommittedPageRpc.Command q,CustomerHrSnapshotArchive.Page page,Runnable current){
        current.run();if(q.mode()==HrHandoffCommittedPageRpc.Mode.APPLY)admission.start(q.target());
        var s=scope(q.target());requireCommittedScope(q,s);
        var original=pageReceipt(q.target(),s,q.page(),page.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::row).toList(),false);
        if(original==null||!original.receipt().equals(finalJournal.requireCommitted(q)))throw conflict();
    }
    void requireActiveCommitted(HrHandoffCommittedPageRpc.Command q,CustomerHrSnapshotArchive.Page page){
        var s=scope(q.target());requireCommittedScope(q,s);
        if(!"PAGES_SEALED".equals(s.state())||pageReceipt(q.target(),s,q.page(),page.members().stream()
                .map(HrHandoffCustomerOriginReader.SnapshotMember::row).toList(),true)==null)throw conflict();
        // 既有接手方出库互斥仍在真实同两actor事务锁内检查；不重授原人票。
        admission.checkReceiver(q.target());
    }
    private void requireCommittedScope(HrHandoffCommittedPageRpc.Command q,Scope s){
        if(s==null||!Set.of("PAGES_SEALED","RELEASED").contains(s.state())||!s.target().equals(q.target())
                ||!s.request().equals(q.reviewed().request())||!s.command().equals(q.originalCommand())||!s.approval().equals(q.approval())
                ||!s.source().equals(q.source())||!s.ref().equals(q.partialRef())||s.broker()!=q.activation().recipientBroker())throw conflict();
    }
    private Receipt pageReceipt(Target t,Scope scope,HrHandoffBatchPlan.Page p,List<CustomerHrResponsibilityCas.LocalItem> frozen){
        return pageReceipt(t,scope,p,frozen,true);
    }
    private Receipt pageReceipt(Target t,Scope scope,HrHandoffBatchPlan.Page p,List<CustomerHrResponsibilityCas.LocalItem> frozen,boolean active){
        var rows=jdbc.query("SELECT page_digest,receipt_id,item_count FROM customer_hr_partial_prepare_page WHERE case_ref=? AND version_no=? AND family_no=? AND page_offset=? FOR UPDATE",
                (r,n)->new Receipt(scope.ref(),r.getString(1),r.getString(2),r.getInt(3),
                        p.last()&&p.family().ordinal()+1==endFamily()),ref(t),t.version(),p.family().ordinal(),p.from());
        if(rows.size()>1)throw conflict();
        if(rows.isEmpty())return null;
        var result=rows.get(0);if(!result.pageDigest().equals(p.digest())||p.items().size()!=result.count())throw conflict();
        var actual=jdbc.query("SELECT resource_kind,resource_id,profile_id,old_broker,profile_identity_revision,item_version FROM customer_hr_partial_prepare_item WHERE case_ref=? AND version_no=? AND family_no=? AND page_offset=?"+(active?" AND active_slot=1":"")+" ORDER BY resource_kind,resource_id",
                (r,n)->new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.valueOf(r.getString(1)),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getString(6)),
                ref(t),t.version(),p.family().ordinal(),p.from());
        var ordered=actual.stream().sorted(Comparator.comparing(CustomerHrResponsibilityCas.LocalItem::kind).thenComparingLong(CustomerHrResponsibilityCas.LocalItem::id)).toList();
        String expected=digest("customer-hr-prepare-page:v1\n"+scope.ref()+"\n"+p.digest()+"\n"+String.join("\n",ordered.stream().map(CustomerHrPartialPreparation::relation).toList()));
        if(actual.size()!=result.count()||!expected.equals(result.receipt())
                ||!ordered.equals(frozen.stream().sorted(Comparator.comparing(CustomerHrResponsibilityCas.LocalItem::kind)
                           .thenComparingLong(CustomerHrResponsibilityCas.LocalItem::id)).toList()))throw conflict();
        return result;
    }

    // 此占位在原普通业务的既有同一锁事务内核；没有真实中央原案释放证时仍拒绝写，不扩大读权限。
    void allowScope(long actor,Long store){
        locked();
        var keys=jdbc.query("SELECT case_ref,version_no FROM customer_hr_partial_prepare_scope WHERE outgoing_id=? AND (? IS NULL OR original_store=?) AND active_slot=1 ORDER BY original_store FOR UPDATE",
                (r,n)->new Key(r.getString(1),r.getLong(2)),actor,store,store);
        for(var key:keys){var s=scope(key);release(s);
            one("UPDATE customer_hr_partial_prepare_scope SET status='RELEASED',active_slot=NULL WHERE case_ref=? AND version_no=? AND active_slot=1",
                    key.ref(),key.version());}
    }
    void allowIncomingHandoff(long actor,long store){
        locked();
        // 既有两经纪事务锁内，B尚有未办结的同店转入案时，不能先封B的新出库清单。
        // 不拦B的普通日常业务，也不按此前是否接手筛选；只有权威原案释放才可开始新交接。
        var keys=jdbc.query("SELECT case_ref,version_no FROM customer_hr_partial_prepare_scope WHERE recipient_id=? AND original_store=? AND active_slot=1 ORDER BY case_ref,version_no FOR UPDATE",
                (r,n)->new Key(r.getString(1),r.getLong(2)),actor,store);
        for(var key:keys){var s=scope(key);
            if(s==null||s.target().source().receiver()!=actor||s.target().originalStore()!=store)throw conflict();
            release(s);
            one("UPDATE customer_hr_partial_prepare_scope SET status='RELEASED',active_slot=NULL WHERE case_ref=? AND version_no=? AND active_slot=1",
                    key.ref(),key.version());}
    }
    void allowResources(String kind,List<Long> ids){
        locked();if(ids.isEmpty())return;
        if(!Set.of("PROFILE","INQUIRY","PROJECT").contains(kind)||ids.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||ids.stream().anyMatch(i->i==null||i<=0)||!ids.equals(ids.stream().distinct().sorted().toList()))throw conflict();
        String markers=String.join(",",Collections.nCopies(ids.size(),"?"));var args=new ArrayList<Object>();args.add(kind);args.addAll(ids);
        record Held(long id,Key key){}
        var held=jdbc.query("SELECT resource_id,case_ref,version_no FROM customer_hr_partial_prepare_item WHERE resource_kind=? AND active_slot=1 AND resource_id IN ("
                +markers+") ORDER BY resource_id FOR UPDATE",(r,n)->new Held(r.getLong(1),new Key(r.getString(2),r.getLong(3))),args.toArray());
        var verified=new HashMap<Key,Release>();var seen=new HashSet<Long>();
        for(var h:held){
            if(!ids.contains(h.id())||!seen.add(h.id()))throw conflict();
            var proof=verified.get(h.key());
            if(proof==null){proof=release(scope(h.key()));verified.put(h.key(),proof);}else proof.current().run();
            // 历史占位保留；真实已无提交的原案只逐项释放当前访问所需，不能把部分释放当成整域效果。
            one("UPDATE customer_hr_partial_prepare_item SET active_slot=NULL WHERE case_ref=? AND version_no=? AND resource_kind=? AND resource_id=? AND active_slot=1",
                    h.key().ref(),h.key().version(),kind,h.id());
        }
    }
    private record Release(Runnable current){}
    private Release release(Scope s){
        if(s==null)throw conflict();
        // 已真实提交且本域全部实际效果落账后，只能凭中央真实COMPLETE可见证去掉活动占位，保留原历史。
        var complete=jdbc.queryForList("""
                 SELECT c.effect_receipt FROM hr_committed_scope c JOIN customer_hr_case_effect e
                    ON e.case_ref=c.case_ref AND e.version_no=c.version_no AND e.target_digest=c.target_digest AND e.receipt_id=c.effect_receipt
                 WHERE c.case_ref=? AND c.version_no=? AND c.target_digest=? AND c.partial_ref=? AND c.effect_receipt IS NOT NULL
                 """,String.class,ref(s.target()),s.target().version(),s.target().binding(),s.ref());
        if(complete.size()>1)throw conflict();
        if(complete.size()==1)return new Release(fence.completedEffectProof(s.target(),complete.get(0)));
        var q=HrHandoffCommandStateRpc.Query.sign(s.target(),s.request(),s.command(),HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL,
                Domain.CUSTOMER,s.ref(),clock.instant(),customer.id(),domainKey);
        var result=central.state(q);if(result==null)throw conflict();
        result.verify(q,marketing,clock.instant());return new Release(()->result.verify(q,marketing,clock.instant()));
    }
    private record Key(String ref,long version){}
    private Scope scope(Target t){return scope(new Key(ref(t),t.version()));}
    private Scope scope(Key key){
        var rows=jdbc.query("""
            SELECT target_digest,target_evidence,user_request,command_digest,approved_digest,attempt_id,capture_id,source_digest,
             outgoing_id,original_store,recipient_broker,partial_ref,next_family,next_offset,status,active_slot,recipient_id
             FROM customer_hr_partial_prepare_scope WHERE case_ref=? AND version_no=? FOR UPDATE
            """,(r,n)->{
                var t=decode(r.getString(2));var req=UUID.fromString(r.getString(3));var attempt=UUID.fromString(r.getString(6));var capture=UUID.fromString(r.getString(7));
                var s=new Scope(t,req,r.getString(4),r.getString(5),attempt,capture,r.getString(8),r.getLong(11),r.getString(12),r.getInt(13),r.getInt(14),r.getString(15));
                if(!key.ref().equals(ref(t))||key.version()!=t.version()||!t.binding().equals(r.getString(1))
                        ||t.source().company()!=company||t.source().outgoing()!=r.getLong(9)||t.originalStore()!=r.getLong(10)||t.source().receiver()!=r.getLong(17)
                        ||!s.ref().equals(reference(t,req,s.command(),s.approval(),attempt,capture,s.source(),s.broker()))
                        ||("RELEASED".equals(s.state())!=(r.getObject(16)==null)))throw conflict();
                return s;
            },key.ref(),key.version());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private static boolean matching(Scope s,HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply p){
        return s.target().equals(q.target())&&s.request().equals(q.originalRequest())&&s.command().equals(q.command())&&s.approval().equals(q.approval())
                &&s.attempt().equals(q.attempt())&&s.capture().equals(p.capture())&&s.source().equals(p.source())&&s.broker()==p.recipientBroker();
    }
    private static String reference(Target t,UUID request,String command,String approved,UUID attempt,UUID capture,String source,long broker){
        return digest("customer-hr-partial-scope:v1\n"+t.binding()+"\n"+request+"\n"+command+"\n"+approved+"\n"+attempt+"\n"+capture+"\n"+source+"\n"+broker);
    }
    private static String relation(CustomerHrResponsibilityCas.LocalItem i){return i.kind()+"\n"+i.id()+"\n"+i.profile()+"\n"+i.oldBroker()+"\n"+i.profileIdentityRevision()+"\n"+i.itemVersion();}
    private static Family first(){return Arrays.stream(Family.values()).filter(f->f.domain()==Domain.CUSTOMER).findFirst().orElseThrow();}
    private static int endFamily(){return Arrays.stream(Family.values()).filter(f->f.domain()==Domain.CUSTOMER).mapToInt(Family::ordinal).max().orElseThrow()+1;}
    private static String ref(Target t){return t.source().caseRef().toString();}
    private String encode(Target t){try{return json.writeValueAsString(t);}catch(com.fasterxml.jackson.core.JsonProcessingException e){throw conflict();}}
    private Target decode(String t){try{return json.readValue(t,Target.class);}catch(com.fasterxml.jackson.core.JsonProcessingException e){throw conflict();}}
    private void locked(){if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw conflict();}
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
