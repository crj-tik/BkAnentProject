package com.bkanent.common.memory;
import com.bkanent.common.authz.AuthorizationContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 同一真实业务来源及原运行计算固定持久许可；相同请求重试不重新发放许可。 */
public final class CustomerHistoryExport {
    public static final String PURPOSE="customer.match.history", MATCH_SCHEMA="customer.match.record.v1", DEMAND_SCHEMA="customer.demand.revision.v1";
    private CustomerHistoryExport(){}
    public record Plan(MemoryShareGrant grant,String exportId,String invocationId,MemoryAssociation association,
                       MemoryJsonValue payload,List<MemorySourceDependency> dependencies,MemoryExportRef ref,MemoryContextKey recipient){}
    public static boolean customerSource(MemorySourceRef source){
        return source.kind()==MemorySourceRef.Kind.DOMAIN_RECORD&&List.of(MATCH_SCHEMA,DEMAND_SCHEMA).contains(source.version().schemaVersion());
    }
    public static MemoryContextKey sourceContext(AuthorizationContext context){
        return new MemoryContextKey(context.actorId(),"supervisor","supervisor-agent",context.sessionId());
    }
    public static Plan plan(CustomerHistorySources.Query query,String task,List<MemorySourceRef> refs){
        var context=query.authorization();var source=sourceContext(context);
        if(refs==null||refs.size()!=2||!refs.stream().allMatch(r->customerSource(r)&&source.equals(r.contextKey())
                &&query.previousRunId().equals(r.sourceEventId()))||refs.stream().map(r->r.version().schemaVersion()).distinct().count()!=2)
            throw new MemoryException(MemoryErrorCode.FORBIDDEN);
        var recipient=new MemoryContextKey(context.actorId(),"customer","customer-agent",context.sessionId());
        var identity=MemoryCanonicalHash.contentHash(List.of(source,context.runId(),task,refs,query.runtimeRef(),query.selectedDemandVersion()));
        String id="customer-history-"+identity;
        var deadline=Instant.ofEpochSecond(context.runHardDeadlineEpochSecond());
        var grant=new MemoryShareGrant(new MemoryGrantRef(id,1),source,
                new MemoryScope(MemoryScope.Kind.TASK_SHARED,null,null,context.runId()),context.runId(),PURPOSE,
                List.of(new MemoryShareGrant.Participant(recipient.domainId(),recipient.agentId(),recipient.conversationId())),
                List.of(MemoryShareGrant.Projection.DURABLE_EXPORT),refs,deadline.minusSeconds(3600),deadline,MemoryShareGrant.State.ACTIVE);
        String export="customer-history-export-"+identity,invocation="customer-history-call-"+identity;
        var association=new MemoryAssociation(context.runId(),context.runId(),task,new MemoryAssociation.DomainSessionRef(source.domainId(),source.conversationId()));
        var payload=MemoryJsonValue.object(Map.of("facts",MemoryJsonValue.object(Map.of(
                "customerId",text(Long.toString(query.customerId())),"recordId",text(query.recordId()),
                "runtimeRef",text(query.runtimeRef()),"demandVersion",text(Long.toString(query.selectedDemandVersion()))))));
        var dependencies=refs.stream().map(r->new MemorySourceDependency(r,null)).toList();
        var version=new MemoryRevision(1,MemoryCanonicalHash.sharedExportHash(export,source,association,invocation,1,
                MemorySharedExportSubmitRequest.SCHEMA_VERSION,grant.grant(),PURPOSE,null,payload,dependencies),MemorySharedExportSubmitRequest.SCHEMA_VERSION);
        return new Plan(grant,export,invocation,association,payload,dependencies,new MemoryExportRef(export,source,version),recipient);
    }
    public static boolean scoped(List<MemorySourceRef> refs){return refs.stream().anyMatch(CustomerHistoryExport::customerSource);}
    /** 特殊客户历史许可只能绑定原新运行及精确目标，不能借一般共享能力扩权。 */
    public static void requireBound(MemoryShareGrant grant,AuthorizationContext context){
        if(!scoped(grant.sources()))return;
        var source=context==null?null:sourceContext(context);
        if(context==null||grant.sources().size()!=2||!grant.sources().stream().allMatch(CustomerHistoryExport::customerSource)
                ||grant.sources().stream().map(r->r.version().schemaVersion()).distinct().count()!=2
                ||grant.sources().stream().map(MemorySourceRef::sourceEventId).distinct().count()!=1
                ||!grant.sourceContext().equals(source)||!PURPOSE.equals(grant.purpose())||!context.runId().equals(grant.matterId())
                ||!new MemoryScope(MemoryScope.Kind.TASK_SHARED,null,null,context.runId()).equals(grant.scope())
                ||!grant.recipients().equals(List.of(new MemoryShareGrant.Participant("customer","customer-agent",context.sessionId())))
                ||!grant.projections().equals(List.of(MemoryShareGrant.Projection.DURABLE_EXPORT))
                ||grant.state()!=MemoryShareGrant.State.ACTIVE||Instant.now().isBefore(grant.validFrom())
                ||!Instant.now().isBefore(grant.validUntil())||grant.validUntil().getEpochSecond()>context.runHardDeadlineEpochSecond())
            throw new MemoryException(MemoryErrorCode.FORBIDDEN);
    }
    public static void requireBoundPayload(MemoryShareGrant grant,MemoryJsonValue payload,String brief,MemoryAssociation association,List<MemorySourceDependency> dependencies){
        if(!scoped(grant.sources()))return;
        if(brief!=null||!grant.matterId().equals(association.runId())||!grant.matterId().equals(association.matterId())
                ||association.a2aTaskId()==null||association.domainSessionRef()==null||
                !grant.sourceContext().domainId().equals(association.domainSessionRef().domainId())||
                !grant.sourceContext().conversationId().equals(association.domainSessionRef().sessionId())||
                !dependencies.equals(grant.sources().stream().map(value->new MemorySourceDependency(value,null)).toList()))
            throw new MemoryException(MemoryErrorCode.FORBIDDEN);
        var match=grant.sources().stream().filter(r->MATCH_SCHEMA.equals(r.version().schemaVersion())).findFirst().orElseThrow();
        var demand=grant.sources().stream().filter(r->DEMAND_SCHEMA.equals(r.version().schemaVersion())).findFirst().orElseThrow();
        if(payload==null||payload.properties()==null||!payload.properties().keySet().equals(java.util.Set.of("facts")))throw new MemoryException(MemoryErrorCode.FORBIDDEN);
        var facts=payload.properties().get("facts").properties();
        if(facts==null||!facts.keySet().equals(java.util.Set.of("customerId","recordId","runtimeRef","demandVersion"))||
                !facts.values().stream().allMatch(value->value.type()==MemoryJsonValue.Type.STRING)||
                !match.sourceId().equals(facts.get("recordId").scalar())||
                !demand.sourceId().equals("demand:"+facts.get("customerId").scalar()+":"+facts.get("demandVersion").scalar())||
                !Long.toString(demand.version().revision()).equals(facts.get("demandVersion").scalar())||
                !facts.get("runtimeRef").scalar().matches("runtime:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}:"+match.version().revision()+":[a-f0-9]{64}"))
            throw new MemoryException(MemoryErrorCode.FORBIDDEN);
    }
    private static MemoryJsonValue text(String value){return new MemoryJsonValue(MemoryJsonValue.Type.STRING,value,null,null);}
    public static void requireGrant(Plan plan,MemoryGrantResponse response){
        if(response==null||!plan.grant().equals(response.grant())||response.exports().size()!=1)
            throw new MemoryException(MemoryErrorCode.FORBIDDEN);
        var export=response.exports().get(0);
        if(!plan.ref().equals(export.committedRef())||!plan.grant().grant().equals(export.grant())||
            !plan.association().equals(export.association())||!plan.payload().equals(export.payload())||
            !plan.dependencies().equals(export.dependencies())||!PURPOSE.equals(export.purpose()))
            throw new MemoryException(MemoryErrorCode.FORBIDDEN);
    }
}
