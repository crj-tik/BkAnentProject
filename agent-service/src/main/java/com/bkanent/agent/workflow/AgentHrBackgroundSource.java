package com.bkanent.agent.workflow;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;

/** 原站内已核保存工作范围；未知或渠道登录不在新来源索引获得任何办理身份。 */
final class AgentHrBackgroundSource {
    private final AgentHrBusinessDomain source;
    private final HrHandoffReadSnapshot snapshot;
    private final HrHandoffLocalSourcePublication publisher;
    AgentHrBackgroundSource(AgentHrBusinessDomain source,HrHandoffReadSnapshot snapshot,HrHandoffLocalSourcePublication publisher){
        this.source=Objects.requireNonNull(source);this.snapshot=Objects.requireNonNull(snapshot);this.publisher=Objects.requireNonNull(publisher);
    }
    HrHandoffLocalSourcePublication.Published captureAndPublish(HrHandoffDomainSourceObservation current){
        if(current==null||current.domain()!=Domain.AGENT)throw conflict();
        return publisher.publish(current,()->local(current));
    }
    private HrHandoffLocalSourcePublication.LocalCut local(HrHandoffDomainSourceObservation current){
        var target=current.target();var cut=source.captureSnapshot(target,snapshot,current::requireCurrent);
        if(cut.unknown())throw conflict();
        var families=cut.familyCuts(target);
        var links=new HashMap<String,HrHandoffStoreDraftJoin.Link>();
        for(var f:families)for(var link:f.storeDraftLinks())if(links.putIfAbsent(link.item(),link)!=null)throw conflict();
        var physical=new ArrayList<HrHandoffLocalSourceIndex.Member>();
        for(var row:cut.rows()){
            // 现行真正可交付站内保存工作；登录、未知渠道结果仍不能因此获得接续办理。
            if(row.family()!=Family.AGENT_RECOVERY_AND_OTHER_WORK||row.plan()!=null||row.login()!=null)throw conflict();
            var ids=new ArrayList<>(List.of(row.run(),row.request()));
            var inherited=cut.inherited().get(row.run());
            if(inherited!=null)ids.add(inherited.binding());
            physical.add(new HrHandoffLocalSourceIndex.Member(row.family(),row.item(),links.get(row.item().opaqueRef()),"STORE_SAVE_RUN",ids));
        }
        return new HrHandoffLocalSourcePublication.LocalCut(families,physical,List.of());
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
