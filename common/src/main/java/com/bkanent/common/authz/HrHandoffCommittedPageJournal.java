package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 原域已提交页的实际效果账本；真实业务CAS在同一事务完成才记页，不盲重做。 */
public final class HrHandoffCommittedPageJournal {
    public record ItemEffect(Item item,String effect){
        public ItemEffect{AuthzContract.require(item!=null);AuthzContract.hash(effect);}
    }
    private record Scope(String domain,String target,String partial,UUID attempt,String source,String approval,String prepared,String activation,long broker,
                         int family,int offset,long pages,long items,String chain,String effect){}
    private record Page(String page,String original,String before,String after,int count,String complete){}
    private final JdbcTemplate jdbc;private final Domain domain;private final HrHandoffFinalPageJournal finalJournal;
    public HrHandoffCommittedPageJournal(JdbcTemplate jdbc,Domain domain,HrHandoffFinalPageJournal finalJournal){
        this.jdbc=Objects.requireNonNull(jdbc);this.domain=Objects.requireNonNull(domain);this.finalJournal=Objects.requireNonNull(finalJournal);
    }
    public HrHandoffCommittedPageHandler.LocalResult page(HrHandoffCommittedPageRpc.Command q,Runnable current,
                        Supplier<List<ItemEffect>> applyActual,Consumer<String> completeActual){
        if(q==null||current==null||q.domain()!=domain||!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw conflict();
        current.run();var original=finalJournal.requireCommitted(q);var t=q.target();String ref=t.source().caseRef().toString();long version=t.version();
        var s=scope(ref,version);
        if(s==null){
            if(q.page().family().ordinal()!=first()||q.page().from()!=0)throw conflict();
            if(q.mode()==HrHandoffCommittedPageRpc.Mode.OBSERVE){current.run();return null;}
            String activation=activation(q);String initial=digest("hr-committed-page-chain:v1\n"+t.binding()+"\n"+domain+"\n"+q.partialRef()+"\n"+q.finalAttempt()+"\n"+activation);
            one("""
                    INSERT INTO hr_committed_scope(case_ref,version_no,domain_name,target_digest,partial_ref,final_attempt,source_digest,approved_digest,
                    prepared_receipt,activation_digest,recipient_broker,next_family,next_offset,page_count,item_count,chain_digest)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,0,0,0,?)
                    """,ref,version,domain.name(),t.binding(),q.partialRef(),q.finalAttempt().toString(),q.source(),q.approval(),q.prepared().get(domain),
                    activation,q.activation().recipientBroker(),first(),initial);
            s=scope(ref,version);
        }
        if(s==null||!matches(s,q))throw conflict();
        var p=q.page();var existing=read(ref,version,p);
        if(existing!=null){
            var effects=members(ref,version,p);
            if(!existing.page().equals(p.digest())||!existing.original().equals(original)||existing.count()!=p.items().size()
                    ||!effects.stream().map(ItemEffect::item).toList().equals(p.items())
                    ||!existing.after().equals(chain(existing.before(),p,original,effects))
                    ||existing.complete()!=null&&!existing.complete().equals(s.effect()))throw conflict();
            current.run();return result(existing);
        }
        if(s.effect()!=null||s.family()!=p.family().ordinal()||s.offset()!=p.from())throw conflict();
        if(q.mode()==HrHandoffCommittedPageRpc.Mode.OBSERVE){current.run();return null;}
        if(applyActual==null||completeActual==null)throw conflict();
        // 实际业务逐项写与本页原收据使用同一事务，任一断言失败整页回滚。
        var effects=List.copyOf(Objects.requireNonNull(applyActual.get()));
        if(!effects.stream().map(ItemEffect::item).toList().equals(p.items())||effects.stream().map(ItemEffect::effect).distinct().count()!=effects.size())throw conflict();
        var after=chain(s.chain(),p,original,effects);long pages=Math.addExact(s.pages(),1),count=Math.addExact(s.items(),effects.size());
        int family=p.last()?p.family().ordinal()+1:p.family().ordinal();int offset=p.last()?0:Math.addExact(p.from(),effects.size());
        boolean end=family==end();
        var effect=end?digest("hr-domain-committed-effect:v1\n"+t.binding()+"\n"+domain+"\n"+s.prepared()+"\n"+s.activation()+"\n"+after+"\n"+pages+"\n"+count):null;
        one("""
                 INSERT INTO hr_committed_page(case_ref,version_no,family_no,page_offset,page_digest,original_receipt,before_chain,after_chain,item_count,complete_receipt)
                 VALUES(?,?,?,?,?,?,?,?,?,?)
                 """,ref,version,p.family().ordinal(),p.from(),p.digest(),original,s.chain(),after,effects.size(),effect);
        for(var i:effects)one("INSERT INTO hr_committed_member(case_ref,version_no,family_no,page_offset,item_ref,item_version,effect_receipt) VALUES(?,?,?,?,?,?,?)",
                ref,version,p.family().ordinal(),p.from(),i.item().opaqueRef(),i.item().versionDigest(),i.effect());
        one("""
                 UPDATE hr_committed_scope SET next_family=?,next_offset=?,page_count=?,item_count=?,chain_digest=?,effect_receipt=?
                 WHERE case_ref=? AND version_no=? AND next_family=? AND next_offset=? AND chain_digest=? AND effect_receipt IS NULL
                 """,family,offset,pages,count,after,effect,ref,version,s.family(),s.offset(),s.chain());
        if(end)completeActual.accept(effect); // 只有真实最后一页提交事务才允许本域整域父票。
        current.run();return result(new Page(p.digest(),original,s.chain(),after,effects.size(),effect));
    }
    private Scope scope(String ref,long ver){
        var rows=jdbc.query("""
                  SELECT domain_name,target_digest,partial_ref,final_attempt,source_digest,approved_digest,prepared_receipt,activation_digest,recipient_broker,
                      next_family,next_offset,page_count,item_count,chain_digest,effect_receipt
                  FROM hr_committed_scope WHERE case_ref=? AND version_no=? FOR UPDATE
                  """,(r,n)->new Scope(r.getString(1),r.getString(2),r.getString(3),UUID.fromString(r.getString(4)),r.getString(5),r.getString(6),r.getString(7),r.getString(8),
                        r.getLong(9),r.getInt(10),r.getInt(11),r.getLong(12),r.getLong(13),r.getString(14),r.getString(15)),ref,ver);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private Page read(String ref,long ver,HrHandoffBatchPlan.Page p){
        var rows=jdbc.query("""
                 SELECT page_digest,original_receipt,before_chain,after_chain,item_count,complete_receipt
                 FROM hr_committed_page WHERE case_ref=? AND version_no=? AND family_no=? AND page_offset=? FOR UPDATE
                 """,(r,n)->new Page(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),r.getString(6)),ref,ver,p.family().ordinal(),p.from());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private List<ItemEffect> members(String ref,long ver,HrHandoffBatchPlan.Page p){
        return jdbc.query("""
              SELECT item_ref,item_version,effect_receipt FROM hr_committed_member WHERE case_ref=? AND version_no=? AND family_no=? AND page_offset=? ORDER BY item_ref
              """,(r,n)->new ItemEffect(new Item(r.getString(1),r.getString(2)),r.getString(3)),ref,ver,p.family().ordinal(),p.from());
    }
    private static String activation(HrHandoffCommittedPageRpc.Command q){
        return digest(new String(q.activation().bytes(),StandardCharsets.US_ASCII)+"\n"+q.activation().signature());
    }
    private boolean matches(Scope s,HrHandoffCommittedPageRpc.Command q){
        return domain.name().equals(s.domain())&&q.target().binding().equals(s.target())&&q.partialRef().equals(s.partial())
                &&q.finalAttempt().equals(s.attempt())&&q.source().equals(s.source())&&q.approval().equals(s.approval())
                &&q.prepared().get(domain).equals(s.prepared())&&activation(q).equals(s.activation())&&q.activation().recipientBroker()==s.broker();
    }
    private static String chain(String before,HrHandoffBatchPlan.Page p,String original,List<ItemEffect> effects){
        return digest("hr-committed-page-edge:v1\n"+before+"\n"+p.digest()+"\n"+original+"\n"
                +String.join("\n",effects.stream().map(i->i.item().canonical()+":"+i.effect()).toList()));
    }
    private static HrHandoffCommittedPageHandler.LocalResult result(Page p){return new HrHandoffCommittedPageHandler.LocalResult(p.after(),p.count(),p.complete());}
    private int first(){return Arrays.stream(Family.values()).filter(f->f.domain()==domain).mapToInt(Family::ordinal).min().orElseThrow();}
    private int end(){return Arrays.stream(Family.values()).filter(f->f.domain()==domain).mapToInt(Family::ordinal).max().orElseThrow()+1;}
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
