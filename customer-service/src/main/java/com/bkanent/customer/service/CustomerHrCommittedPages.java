package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 当前原客户/原询单/原楼盘的已提交同案局部效果。原数据CAS共用旧权威实现，页面回执不提前对外可见。 */
final class CustomerHrCommittedPages {
    private final JdbcTemplate jdbc;private final long company;private final Clock clock;private final CustomerHrPartialPreparation partial;
    private final HrHandoffCommittedPageJournal journal;private final HrHandoffCommittedPageHandler port;private final TransactionTemplate tx;
    CustomerHrCommittedPages(JdbcTemplate jdbc,long company,Pin marketing,Pin auth,Pin customer,PrivateKey signer,Clock clock,
                             HrHandoffCommandStateRpc central,CustomerHrPartialPreparation partial){
        if(company<=0)throw conflict();
        this.jdbc=Objects.requireNonNull(jdbc);this.company=company;this.clock=Objects.requireNonNull(clock);this.partial=Objects.requireNonNull(partial);
        journal=new HrHandoffCommittedPageJournal(jdbc,Domain.CUSTOMER,new HrHandoffFinalPageJournal(jdbc,Domain.CUSTOMER,marketing,auth,clock));
        port=new HrHandoffCommittedPageHandler(Domain.CUSTOMER,marketing,auth,customer,signer,clock,central,this::page,this::page);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    HrHandoffCommittedPageRpc port(){return port;}
    private HrHandoffCommittedPageHandler.LocalResult page(HrHandoffCommittedPageRpc.Command q,Runnable current){
        if(q.target().source().company()!=company)throw conflict();
        var exact=partial.committedArchive(q,current);
        return tx.execute(st->{
            partial.lockCommitted(q,exact,current);
            return journal.page(q,current,()->applyActual(q,exact,current),effect->completeActual(q,effect));
        });
    }
    private List<HrHandoffCommittedPageJournal.ItemEffect> applyActual(HrHandoffCommittedPageRpc.Command q,CustomerHrSnapshotArchive.Page exact,Runnable current){
        partial.requireActiveCommitted(q,exact);var t=q.target();var result=new HashMap<String,HrHandoffCommittedPageJournal.ItemEffect>();
        var members=exact.members().stream().sorted(Comparator.comparing((HrHandoffCustomerOriginReader.SnapshotMember m)->m.row().kind())
                .thenComparingLong(m->m.row().id())).toList();
        for(var m:members){
            var row=m.row();current.run();
            if(row.kind()==CustomerHrResponsibilityCas.Kind.INQUIRY){
                // 先前真实原档页已写入同原案的具体效果，才能搬同一原询单；绝不靠孤立原询单猜档案或经办。
                var related=jdbc.queryForList("""
                    SELECT p.id FROM customer_profile p JOIN customer_hr_committed_resource h ON h.resource_kind='PROFILE' AND h.resource_id=p.id
                    JOIN customer_hr_partial_prepare_item i ON i.case_ref=h.case_ref AND i.version_no=h.version_no AND i.resource_kind=h.resource_kind AND i.resource_id=h.resource_id
                    WHERE p.id=? AND p.owner_user_id=? AND p.broker_id=? AND p.identity_revision=? AND p.deleted=0
                      AND h.case_ref=? AND h.version_no=? AND h.original_owner=? AND h.original_broker=? AND h.next_owner=? AND h.next_broker=?
                      AND i.profile_identity_revision=?
                    """,Long.class,row.profile(),t.source().receiver(),q.activation().recipientBroker(),row.profileIdentityRevision(),
                        t.source().caseRef().toString(),t.version(),t.source().outgoing(),row.oldBroker(),t.source().receiver(),q.activation().recipientBroker(),row.profileIdentityRevision());
                if(!related.equals(List.of(row.profile())))throw conflict();
            }
            String receipt=digest("customer-hr-committed-resource:v1\n"+t.binding()+"\n"+q.approval()+"\n"+q.prepared().get(Domain.CUSTOMER)+"\n"+m.item().opaqueRef()+":"+m.item().versionDigest()
                    +"\n"+row.kind()+"\n"+row.id()+"\n"+row.profile()+"\n"+row.oldBroker()+"\n"+row.profileIdentityRevision());
            one("""
                  INSERT INTO customer_hr_committed_resource(case_ref,version_no,resource_kind,resource_id,item_ref,item_version,original_owner,original_broker,next_owner,next_broker,effect_receipt)
                  VALUES(?,?,?,?,?,?,?,?,?,?,?)
                  """,t.source().caseRef().toString(),t.version(),row.kind().name(),row.id(),m.item().opaqueRef(),m.item().versionDigest(),
                    t.source().outgoing(),row.oldBroker(),t.source().receiver(),q.activation().recipientBroker(),receipt);
            CustomerHrResponsibilityCas.applyOriginalItem(jdbc,t,company,q.activation().recipientBroker(),clock,row);
            if(result.put(m.item().opaqueRef(),new HrHandoffCommittedPageJournal.ItemEffect(m.item(),receipt))!=null)throw conflict();
        }
        return exact.members().stream().map(m->result.get(m.item().opaqueRef())).toList();
    }
    private void completeActual(HrHandoffCommittedPageRpc.Command q,String effect){
        var t=q.target();
        // 仅实际末页的实际原项全部落账后才写旧域效果父回执。新项历史不会被旧表覆盖。
        one("INSERT INTO customer_hr_case_effect(case_ref,version_no,target_digest,decision_digest,source_digest,receipt_id) VALUES(?,?,?,?,?,?)",
                t.source().caseRef().toString(),t.version(),t.binding(),q.approval(),q.source(),effect);
    }
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
