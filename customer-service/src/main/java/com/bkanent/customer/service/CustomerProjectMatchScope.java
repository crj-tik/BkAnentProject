package com.bkanent.customer.service;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 独立楼盘只转有明确关系来源的新业务，不按候选、地区、旧档案或原会话推断。 */
@Service
public final class CustomerProjectMatchScope {
    public record Selection(long relation,long version,String binding){}
    public record Stamp(long relation,long source,long version,long company,long actor,long broker,String binding,String projectKey){}
    private final JdbcTemplate jdbc;
    private final org.springframework.beans.factory.ObjectProvider<CustomerHrCaseBusinessFence> fences;
    public CustomerProjectMatchScope(JdbcTemplate jdbc,org.springframework.beans.factory.ObjectProvider<CustomerHrCaseBusinessFence> fences){
        this.jdbc=jdbc;this.fences=fences;
    }
    public static Selection selection(JsonNode body){
        if(!body.has("projectRelation"))return null;
        var node=body.get("projectRelation");var criteria=body.path("criteria");
        // 仅本次完整明确条件：不借旧会话、整档、历史重开或其他项目的任何偏好。
        if(body.has("useArchive")||body.has("historySelection")||body.has("regionMentions")
                ||body.has("runtime")&&(body.path("runtime").size()!=1||body.at("/runtime/expectedRevision").asLong(-1)!=0)
                ||!criteria.isObject()||!MatchingHardCriteria.missing(criteria).isEmpty()
                ||!java.util.Set.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea").containsAll(
                        java.util.stream.StreamSupport.stream(java.util.Spliterators.spliteratorUnknownSize(criteria.fieldNames(),0),false).toList()))throw invalid();
        var regions=criteria.path("regionRefs");var unique=new java.util.HashSet<String>();
        if(regions.size()>20)throw invalid();
        for(var region:regions)if(!region.isTextual()||!region.textValue().matches("[0-9]{6}")||!unique.add(region.textValue()))throw invalid();
        try{MatchingHardCriteria.yuan(new java.math.BigDecimal(criteria.path("budgetUpperYuan").textValue()),"YUAN");}
        catch(RuntimeException bad){throw invalid();}
        try{return new Selection(Long.parseLong(node.path("relationId").textValue()),Long.parseLong(node.path("expectedVersion").textValue()),
            node.path("bindingRef").textValue());}catch(RuntimeException bad){throw invalid();}
    }
    public Stamp workflow(long source,Selection selection,boolean lock){
        var lease=A2aCredentialContext.required();var ctx=lease.authorizationContext();
        var stamp=require(selection.relation(),ctx,lock);
        if(stamp.source()!=source)throw denied();
        if(selection.version()!=stamp.version()||!stamp.binding().equals(selection.binding()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        lease.verify();return stamp;
    }
    public Stamp read(long relation){
        var scope=AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.read.all")?"customer.read.all":"customer.read");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        var stamp=require(relation,scope.context(),false);AuthzRequestScope.requireCurrent();return stamp;
    }
    private Stamp require(long relation,AuthorizationContext ctx,boolean lock){
        var broker=ctx.businessIdentities().get("BROKER");
        if(relation<1||ctx.companyId()==null||broker==null||broker<1)throw denied();
        var fence=fences.getIfAvailable();
        // 未配置中央可见性门禁时不得认定交接已生效。
        if(fence==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var c=lock?CustomerBuyerProjectRelationService.lockForCurrentBusiness(jdbc,fence,relation,ctx.companyId()):
            CustomerBuyerProjectRelationService.resolveForCompany(jdbc,fence,relation,false,ctx.companyId());
        if(!Long.toString(c.actor()).equals(ctx.actorId())||c.broker()!=broker)throw denied();
        return new Stamp(relation,c.original().source(),c.version(),ctx.companyId(),c.actor(),c.broker(),c.binding(),c.original().project());
    }
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
