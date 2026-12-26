package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 同原局部无效果准备的最终核证游标。必须由实际域在原锁事务中核过真实新旧页才调用，不办理业务效果。 */
public final class HrHandoffFinalPageJournal {
    public record Result(String partialRef,String pageDigest,String proof,int count,String preparedReceipt){}
    private record Scope(String domain,String target,String partial,UUID oldAttempt,UUID actualAttempt,UUID oldCapture,UUID actualCapture,
                         String source,String approval,long broker,int family,int offset,long pages,long items,String chain,String prepared){}
    private record Page(String page,String original,String before,String after,int count,String prepared){}
    private final JdbcTemplate jdbc;
    private final Domain domain;
    private final Pin market,auth;
    private final Clock clock;
    public HrHandoffFinalPageJournal(JdbcTemplate jdbc,Domain domain,Pin market,Pin auth,Clock clock){
        this.jdbc=Objects.requireNonNull(jdbc);this.domain=Objects.requireNonNull(domain);this.market=Objects.requireNonNull(market);
        this.auth=Objects.requireNonNull(auth);this.clock=Objects.requireNonNull(clock);
        if(market.key().equals(auth.key()))throw conflict();
    }
    public Result append(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p,String actualPriorReceipt){
        if(q==null||p==null||actualPriorReceipt==null||!actualPriorReceipt.matches("[a-f0-9]{64}")
                ||!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw conflict();
        p.verify(q,domain,market,auth,clock.instant());
        var t=q.target();String ref=t.source().caseRef().toString();long version=t.version();
        var s=scope(ref,version);
        if(s==null){
            if(q.page().family().ordinal()!=first()||q.page().from()!=0)throw conflict();
            String initial=digest("hr-final-checked-page-chain:v1\n"+t.binding()+"\n"+domain.name()+"\n"+q.partialRef()+"\n"
                    +q.preparedAttempt()+"\n"+q.finalAttempt()+"\n"+p.preparedCapture()+"\n"+p.finalCapture()+"\n"+p.source()+"\n"+q.approval());
            one("""
                 INSERT INTO hr_final_prepare_scope(case_ref,version_no,domain_name,target_digest,partial_ref,prepared_attempt,final_attempt,
                 prepared_capture,final_capture,source_digest,approved_digest,recipient_broker,next_family,next_offset,page_count,item_count,chain_digest)
                 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,0,?)
                 """,ref,version,domain.name(),t.binding(),q.partialRef(),q.preparedAttempt().toString(),q.finalAttempt().toString(),
                    p.preparedCapture().toString(),p.finalCapture().toString(),p.source(),q.approval(),p.recipientBroker(),first(),initial);
            s=scope(ref,version);
        }
        if(s==null||!matches(s,q,p))throw conflict();
        var old=page(ref,version,q.page());
        if(old!=null){
            if(!old.page().equals(q.page().digest())||!old.original().equals(actualPriorReceipt)
                    ||old.count()!=q.page().items().size()||!old.after().equals(nextChain(old.before(),q.page(),actualPriorReceipt))
                    ||old.prepared()!=null&&!old.prepared().equals(s.prepared()))throw conflict();
            p.verify(q,domain,market,auth,clock.instant());
            return result(q,old);
        }
        if(s.prepared()!=null||s.family()!=q.page().family().ordinal()||s.offset()!=q.page().from())throw conflict();
        var page=q.page();var chain=nextChain(s.chain(),page,actualPriorReceipt);
        long pages=Math.addExact(s.pages(),1),items=Math.addExact(s.items(),page.items().size());
        int family=page.last()?page.family().ordinal()+1:page.family().ordinal();
        int offset=page.last()?0:Math.addExact(page.from(),page.items().size());boolean end=family==end();
        var prepared=end?digest("hr-domain-final-prepared:v1\n"+t.binding()+"\n"+domain.name()+"\n"+q.partialRef()+"\n"+q.approval()
                +"\n"+p.source()+"\n"+p.recipientBroker()+"\n"+chain+"\n"+pages+"\n"+items):null;
        one("""
            INSERT INTO hr_final_prepare_page(case_ref,version_no,family_no,page_offset,page_digest,original_receipt,before_chain,after_chain,item_count,final_receipt)
            VALUES(?,?,?,?,?,?,?,?,?,?)
            """,ref,version,page.family().ordinal(),page.from(),page.digest(),actualPriorReceipt,s.chain(),chain,page.items().size(),prepared);
        one("""
            UPDATE hr_final_prepare_scope SET next_family=?,next_offset=?,page_count=?,item_count=?,chain_digest=?,prepared_receipt=?
            WHERE case_ref=? AND version_no=? AND next_family=? AND next_offset=? AND chain_digest=? AND prepared_receipt IS NULL
            """,family,offset,pages,items,chain,prepared,ref,version,s.family(),s.offset(),s.chain());
        p.verify(q,domain,market,auth,clock.instant());
        return result(q,new Page(page.digest(),actualPriorReceipt,s.chain(),chain,page.items().size(),prepared));
    }
    public Result observe(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p,String actualPriorReceipt){
        if(q==null||p==null||actualPriorReceipt==null||!actualPriorReceipt.matches("[a-f0-9]{64}")
                ||!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw conflict();
        p.verify(q,domain,market,auth,clock.instant());
        var t=q.target();String ref=t.source().caseRef().toString();var s=scope(ref,t.version());
        if(s==null){
            if(q.page().family().ordinal()!=first()||q.page().from()!=0)throw conflict();
            p.verify(q,domain,market,auth,clock.instant());return null;
        }
        if(!matches(s,q,p))throw conflict();
        var old=page(ref,t.version(),q.page());
        if(old==null){
            if(s.prepared()!=null||s.family()!=q.page().family().ordinal()||s.offset()!=q.page().from())throw conflict();
            p.verify(q,domain,market,auth,clock.instant());return null;
        }
        boolean last=q.page().last()&&q.page().family().ordinal()+1==end();
        if(!old.page().equals(q.page().digest())||!old.original().equals(actualPriorReceipt)
                ||old.count()!=q.page().items().size()||!old.after().equals(nextChain(old.before(),q.page(),actualPriorReceipt))
                ||last!=(old.prepared()!=null)||old.prepared()!=null&&!old.prepared().equals(s.prepared()))throw conflict();
        p.verify(q,domain,market,auth,clock.instant());return result(q,old);
    }
    /** 已提交恢复只读原实际最终页/真实域聚合，不重新取新源或刷新旧审批。 */
    public String requireCommitted(HrHandoffCommittedPageRpc.Command q){
        if(q==null||!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw conflict();
        q.verify(q.mode(),domain,market,auth,clock.instant());
        var t=q.target();var ref=t.source().caseRef().toString();var s=scope(ref,t.version());
        if(s==null||!domain.name().equals(s.domain())||!t.binding().equals(s.target())||!q.partialRef().equals(s.partial())
                ||!q.finalAttempt().equals(s.actualAttempt())||!q.source().equals(s.source())||!q.approval().equals(s.approval())
                ||q.activation().recipientBroker()!=s.broker()||s.prepared()==null||!s.prepared().equals(q.prepared().get(domain))
                ||s.family()!=end()||s.offset()!=0)throw conflict();
        var actual=page(ref,t.version(),q.page());
        if(actual==null||!actual.page().equals(q.page().digest())||actual.count()!=q.page().items().size()
                ||!actual.after().equals(nextChain(actual.before(),q.page(),actual.original())))throw conflict();
        q.verify(q.mode(),domain,market,auth,clock.instant());return actual.original();
    }
    private Scope scope(String ref,long version){
        var rows=jdbc.query("""
                SELECT domain_name,target_digest,partial_ref,prepared_attempt,final_attempt,prepared_capture,final_capture,source_digest,approved_digest,
                    recipient_broker,next_family,next_offset,page_count,item_count,chain_digest,prepared_receipt
                FROM hr_final_prepare_scope WHERE case_ref=? AND version_no=? FOR UPDATE
                """,(r,n)->new Scope(r.getString(1),r.getString(2),r.getString(3),UUID.fromString(r.getString(4)),UUID.fromString(r.getString(5)),
                    UUID.fromString(r.getString(6)),UUID.fromString(r.getString(7)),r.getString(8),r.getString(9),r.getLong(10),
                    r.getInt(11),r.getInt(12),r.getLong(13),r.getLong(14),r.getString(15),r.getString(16)),ref,version);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private Page page(String ref,long version,HrHandoffBatchPlan.Page p){
        var rows=jdbc.query("""
                SELECT page_digest,original_receipt,before_chain,after_chain,item_count,final_receipt
                FROM hr_final_prepare_page WHERE case_ref=? AND version_no=? AND family_no=? AND page_offset=? FOR UPDATE
                """,(r,n)->new Page(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),r.getString(6)),ref,version,p.family().ordinal(),p.from());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private boolean matches(Scope s,HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p){
        return domain.name().equals(s.domain())&&s.target().equals(q.target().binding())&&s.partial().equals(q.partialRef())
                &&s.oldAttempt().equals(q.preparedAttempt())&&s.actualAttempt().equals(q.finalAttempt())
                &&s.oldCapture().equals(p.preparedCapture())&&s.actualCapture().equals(p.finalCapture())&&s.source().equals(p.source())
                &&s.approval().equals(q.approval())&&s.broker()==p.recipientBroker();
    }
    private static String nextChain(String prior,HrHandoffBatchPlan.Page p,String exactReceipt){
        return digest("hr-final-checked-page-edge:v1\n"+prior+"\n"+p.family().name()+"\n"+p.from()+"\n"+p.digest()+"\n"+exactReceipt+"\n"+p.items().size());
    }
    private static Result result(HrHandoffFinalPreparePageRpc.Request q,Page p){return new Result(q.partialRef(),p.page(),p.after(),p.count(),p.prepared());}
    private int first(){return Arrays.stream(Family.values()).filter(f->f.domain()==domain).mapToInt(Family::ordinal).min().orElseThrow();}
    private int end(){return Arrays.stream(Family.values()).filter(f->f.domain()==domain).mapToInt(Family::ordinal).max().orElseThrow()+1;}
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
