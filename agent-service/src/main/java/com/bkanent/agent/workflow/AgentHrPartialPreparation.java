package com.bkanent.agent.workflow;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Agent实际可接续原站内SAVE的局部无效果准备；不接一般执行、私人会话、登录或渠道操作。 */
final class AgentHrPartialPreparation {
    private final HrHandoffLocalPartialPreparation journal;
    private final HrHandoffDomainPreparePageRpc port;
    private final HrHandoffDomainFinalPageRpc finalPort;
    private final HrHandoffCommittedPageRpc committedPort;
    AgentHrPartialPreparation(JdbcTemplate jdbc,long company,Pin marketing,Pin auth,Pin local,PrivateKey signer,
                              HrHandoffCommandStateRpc central,HrHandoffLocalSourceIndex index,AgentHrBusinessDomain domain,
                              AgentHrScopeAdmission admission,Clock clock){
        journal=new HrHandoffLocalPartialPreparation(jdbc,Domain.AGENT,company,marketing,auth,local,signer,central,index,
                new HrHandoffLocalPartialPreparation.NativePage(){
                    @Override public void lock(Target target){admission.lock(target);}
                    @Override public void requireOldScope(Target target){admission.requireOldScope(target);}
                    @Override public void validate(Target target,HrHandoffLocalSourceIndex.Page page){domain.validateSnapshotPage(target,page);}
                    @Override public List<HrHandoffLocalPartialPreparation.Resource> resources(HrHandoffLocalSourceIndex.Member item){
                        if(item.family()!=Family.AGENT_RECOVERY_AND_OTHER_WORK||!"STORE_SAVE_RUN".equals(item.kind())||item.locators().size()<2||item.locators().size()>3)
                            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                        return List.of(new HrHandoffLocalPartialPreparation.Resource("STORE_SAVE_RUN",item.locators().get(0)));
                    }
                    @Override public void requireOldResource(Target target,HrHandoffLocalPartialPreparation.Resource resource){admission.requireStoreDraftForHandoff(target,resource.key());}
                    @Override public void requireOldResource(HrHandoffLocalPartialPreparation.Resource resource){
                        if(!admission.releaseStoreDraft(resource.key()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                    }
                },clock);
        admission.bindPartial(journal);
        port=new HrHandoffDomainPreparePageHandler(Domain.AGENT,marketing,auth,local,signer,clock,
                (q,p)->local(observe(q,p)),(q,p)->local(prepare(q,p)));
        finalPort=new HrHandoffDomainFinalPageHandler(Domain.AGENT,marketing,auth,local,signer,clock,journal::observeFinalPage,journal::finalizePage);
        committedPort=journal.bindCommitted(new HrHandoffLocalPartialPreparation.NativeCommitted(){
            @Override public List<HrHandoffCommittedPageJournal.ItemEffect> apply(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page p){return domain.applyCommittedPage(q,p);}
            @Override public void complete(HrHandoffCommittedPageRpc.Command q,String effect){domain.completeCommittedPage(q,effect);}
            @Override public void requireComplete(Target t,String effect){domain.requireCommittedComplete(t,effect);}
        });

    }
    HrHandoffDomainPreparePageRpc port(){return port;}
    HrHandoffDomainFinalPageRpc finalPort(){return finalPort;}
    HrHandoffCommittedPageRpc committedPort(){return committedPort;}
    HrHandoffFinalPageJournal.Result finalizePage(HrHandoffFinalPreparePageRpc.Request q,HrHandoffFinalPreparePageRpc.Reply p){return journal.finalizePage(q,p); }
    private static HrHandoffDomainPreparePageHandler.LocalReceipt local(HrHandoffLocalPartialPreparation.Receipt r){
        return r==null?null:new HrHandoffDomainPreparePageHandler.LocalReceipt(r.partialRef(),r.receipt(),r.count(),r.pagesSealed());
    }
    HrHandoffLocalPartialPreparation.Receipt observe(HrHandoffBatchPrepareRpc.Request q,HrHandoffBatchPrepareRpc.Reply p){return journal.observe(q,p);}
    HrHandoffLocalPartialPreparation.Receipt prepare(HrHandoffBatchPrepareRpc.Request request,HrHandoffBatchPrepareRpc.Reply permit){
        return journal.prepare(request,permit);
    }
}
