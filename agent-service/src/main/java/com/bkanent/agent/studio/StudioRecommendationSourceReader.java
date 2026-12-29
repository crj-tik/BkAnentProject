package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.a2a.workflow.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.common.listing.RecommendationSelectionSource.*;
import com.bkanent.common.rpc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import java.util.*;

/** 从原受信工件与当前Customer原账读取条件；不同于浏览器回传的自报条件。 */
@Component
public final class StudioRecommendationSourceReader {
    private final ObjectProvider<CustomerRecommendationSourceRpcService> customers;
    private final ObjectProvider<ListingRecommendationSourceRpcService> listings;
    private final AgentAuthorizationProperties auth;
    private final ObjectMapper json;
    public StudioRecommendationSourceReader(ObjectProvider<CustomerRecommendationSourceRpcService> customers,
            ObjectProvider<ListingRecommendationSourceRpcService> listings,AgentAuthorizationProperties auth,ObjectMapper json){
        this.customers=customers;this.listings=listings;this.auth=auth;this.json=json;
    }
    public record Criteria(JsonNode value,String hash,String projectKey,String customerId){}
    static AgentAuthorizationScope.Entry require(String owner,boolean formal,boolean create){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(owner);var ctx=entry.session().context();
        if(ctx.companyId()==null||ctx.companyId()<=0||ctx.businessIdentities().getOrDefault("BROKER",0L)<=0)
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        entry.session().requirePermission("agent.workflow.artifact.read");
        entry.session().requirePermission(ctx.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        entry.session().requirePermission("compare.report.read.own");
        if(create)entry.session().requirePermission("compare.report.create");
        if(formal){
            entry.session().requirePermission(ctx.allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
            entry.session().requirePermission(ctx.allowedOperations().contains("customer.match.all")?"customer.match.all":"customer.match.own");
        }
        return entry;
    }
    private static AuthzResponse authorization(AgentAuthorizationScope.Entry entry){
        return new AuthzResponse(entry.session().snapshot(),entry.session().context(),entry.session().freshness());
    }
    Criteria criteria(String owner,JsonNode content,String run,String session){
        boolean formal=content.has("customerMatchSource");var entry=require(owner,formal,true);
        String hash=content.path("criteriaHash").textValue();JsonNode criteria;
        String key=null,customer=null;
        if(formal){
            var provider=customers.getIfAvailable();
            if(!auth.isEnabled()||provider==null)throw StudioException.unavailable("当前买方来源暂不可核实");
            var pointer=content.path("customerMatchSource");var relation=pointer.path("projectRelation");
            if(!run.equals(pointer.path("runId").textValue())||!session.equals(pointer.path("sessionId").textValue()))throw changed();
            customer=pointer.path("customerId").textValue();
            var query=new CustomerQuery(run,session,pointer.path("recordId").textValue(),customer,
                relation.path("relationId").asLong(),relation.path("expectedVersion").asLong(),relation.path("bindingRef").textValue(),hash,authorization(entry));
            try{
                var result=provider.criteria(query,RecommendationSelectionSource.sign("customer-service",
                    AuthzRpcOperation.CHECK_CUSTOMER_RECOMMENDATION_SOURCE,query.digest(),auth.getKeyId(),auth.signingKey()));
                if(result==null)throw changed();
                criteria=json.readTree(result.criteriaJson());key=result.projectKey();
            }catch(AuthzException e){throw e;}catch(StudioException e){throw e;}
            catch(Exception unavailable){throw StudioException.unavailable("当前买方来源暂不可核实");}
            if(MatchingDemandRuntime.reference(criteria)==null)throw changed();
        }else{
            criteria=content.path("criteria");
            if(criteria.has("provenanceRefs"))throw changed();
        }
        if(hash==null||!hash.equals(MatchingCandidateProjection.criteriaHash(criteria))
                ||!MatchingHardCriteria.missing(criteria).isEmpty())throw changed();
        for(var region:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw changed();
        require(owner,formal,true);
        return new Criteria(criteria,hash,key,customer);
    }
    /** 临时沿用原保存条件；正式买方每次委托原权威Customer读取同关系最新正式已确认条件。 */
    Criteria regenerationCriteria(String owner,JsonNode original,String run,String session){
        if(!original.has("customerMatchSource"))return criteria(owner,original,run,session);
        var entry=require(owner,true,true);var provider=customers.getIfAvailable();
        if(!auth.isEnabled()||provider==null)throw StudioException.unavailable("当前楼盘正式需求暂不可核实，原报告保留");
        var pointer=original.path("customerMatchSource");var relation=pointer.path("projectRelation");
        if(!run.equals(pointer.path("runId").textValue())||!session.equals(pointer.path("sessionId").textValue()))throw changed();
        String customer=pointer.path("customerId").textValue();
        var query=new CustomerQuery(run,session,pointer.path("recordId").textValue(),customer,
            relation.path("relationId").asLong(),relation.path("expectedVersion").asLong(),relation.path("bindingRef").textValue(),
            original.path("criteriaHash").textValue(),authorization(entry));
        try{
            var result=provider.regenerationCriteria(query,RecommendationSelectionSource.sign("customer-service",
                AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_REGENERATION,query.digest(),auth.getKeyId(),auth.signingKey()));
            if(result==null)throw changed();
            var criteria=json.readTree(result.criteriaJson());
            if(criteria.path("provenanceRefs").size()!=1
                    ||!criteria.at("/provenanceRefs/0").asText().matches("formal-demand:[1-9][0-9]{0,18}:[a-f0-9]{64}")
                    ||!MatchingHardCriteria.missing(criteria).isEmpty())throw changed();
            for(var region:criteria.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw changed();
            require(owner,true,true);
            return new Criteria(criteria,MatchingCandidateProjection.criteriaHash(criteria),result.projectKey(),customer);
        }catch(AuthzException e){
            if(e.code()==AuthzErrorCode.CONTEXT_CONFLICT)throw StudioException.conflict("FORMAL_DEMAND_UNAVAILABLE","当前楼盘正式需求尚无法核实，原报告保留");
            throw e;
        }catch(StudioException e){throw e;}
        catch(Exception unavailable){throw StudioException.unavailable("当前楼盘正式需求暂不可核实，原报告保留");}
    }

    /** 历史不依赖新建能力；正式原账仅返回核权结论，不读取新需求或重新推荐。 */
    void authorizeCustomerHistory(String owner,JsonNode content,String run,String session){
        var entry=require(owner,true,false);
        var provider=customers.getIfAvailable();
        if(!auth.isEnabled()||provider==null)throw StudioException.unavailable("历史买方授权暂不可核实");
        var pointer=content.path("customerMatchSource");var relation=pointer.path("projectRelation");
        if(!run.equals(pointer.path("runId").textValue())||!session.equals(pointer.path("sessionId").textValue()))throw changed();
        var query=new CustomerQuery(run,session,pointer.path("recordId").textValue(),pointer.path("customerId").textValue(),
            relation.path("relationId").asLong(),relation.path("expectedVersion").asLong(),relation.path("bindingRef").textValue(),
            content.path("criteriaHash").textValue(),authorization(entry));
        try{
            if(!provider.history(query,RecommendationSelectionSource.sign("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_HISTORY,
                query.digest(),auth.getKeyId(),auth.signingKey())))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }catch(AuthzException e){throw e;}catch(StudioException e){throw e;}
        catch(RuntimeException unavailable){throw StudioException.unavailable("历史买方授权暂不可核实");}
        require(owner,true,false);
    }
    /** 通用比较沿用原角色和房源授权，不附加买方业务角色或推荐条件。 */
    static AgentAuthorizationScope.Entry requireStudioComparison(String owner){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(owner);
        entry.session().requirePermission("agent.workflow.artifact.read");
        entry.session().requirePermission("compare.report.create");
        entry.session().requirePermission("compare.report.read.own");
        entry.session().requirePermission(entry.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        return entry;
    }
    StudioComparisonReply createStudioComparison(String owner,List<HistorySource> expected){
        var entry=requireStudioComparison(owner);
        var provider=listings.getIfAvailable();
        if(!auth.isEnabled()||provider==null)throw StudioException.unavailable("实际房源对比服务暂不可用");
        var query=new StudioComparisonQuery(expected,authorization(entry));
        var proof=RecommendationSelectionSource.sign("listing-master-service",AuthzRpcOperation.CREATE_LISTING_STUDIO_COMPARISON,
            query.digest(),auth.getKeyId(),auth.signingKey());
        try{
            var response=provider.createStudioComparison(query,proof);
            if(response==null||!proof.requestId().equals(response.requestId())||!expected.equals(response.sources().stream()
                    .map(s->new HistorySource(s.listingRef(),s.revision(),s.contentHash())).toList()))
                throw StudioException.unavailable("实际报告与原选择不一致");
            requireStudioComparison(owner);
            return response;
        }catch(AuthzException denied){
            if(denied.code()==AuthzErrorCode.CONTEXT_CONFLICT)throw changed();
            throw denied;
        }catch(StudioException e){throw e;}catch(RuntimeException unavailable){
            throw StudioException.unavailable("实际房源对比尚未完成");
        }
    }

    ComparisonFreshness history(String owner,String reportId,List<HistorySource> expected){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(owner);
        entry.session().requirePermission("agent.workflow.artifact.read");
        entry.session().requirePermission("compare.report.read.own");
        entry.session().requirePermission(entry.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        var provider=listings.getIfAvailable();
        if(!auth.isEnabled()||provider==null)throw StudioException.unavailable("历史房源授权暂不可核实");
        var query=new HistoryQuery(reportId,expected,authorization(entry));
        var proof=RecommendationSelectionSource.sign("listing-master-service",AuthzRpcOperation.CHECK_LISTING_COMPARISON_HISTORY,
            query.digest(),auth.getKeyId(),auth.signingKey());
        try{
            var result=provider.history(query,proof);
            if(result==null||!proof.requestId().equals(result.requestId()))throw StudioException.unavailable("历史报告授权暂不可核实");
            entry.requireActor(owner);entry.session().requirePermission("compare.report.read.own");
            entry.session().requirePermission("agent.workflow.artifact.read");
            entry.session().requirePermission(entry.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
            return result.freshness();
        }catch(AuthzException e){throw e;}catch(StudioException e){throw e;}
        catch(RuntimeException unavailable){throw StudioException.unavailable("历史报告授权暂不可核实");}
    }
    ListingBuyerMatchRead.Reply page(String owner,Criteria criteria,String region,String cursor){
        var entry=require(owner,criteria.customerId()!=null,true);
        var provider=listings.getIfAvailable();
        if(!auth.isEnabled()||provider==null)throw StudioException.unavailable("当前房源筛选暂不可用");
        var query=new CandidatesQuery(criteria.value().toString(),region,cursor,criteria.projectKey(),authorization(entry));
        var proof=RecommendationSelectionSource.sign("listing-master-service",AuthzRpcOperation.READ_LISTING_RECOMMENDATION_CANDIDATES,
            query.digest(),auth.getKeyId(),auth.signingKey());
        try{
            var reply=provider.candidates(query,proof);
            if(reply==null||!proof.requestId().equals(reply.requestId()))throw changed();
            require(owner,criteria.customerId()!=null,true);
            return reply;
        }catch(AuthzException e){throw e;}catch(StudioException e){throw e;}
        catch(RuntimeException unavailable){throw StudioException.unavailable("当前房源筛选暂不可用");}
    }
    static StudioException authorizationFailure(AuthzException denied){
        return new StudioException(org.springframework.http.HttpStatus.valueOf(denied.code().httpStatus()),denied.code().name(),
            "原推荐业务授权或来源关系已变化，请重新核对");
    }
    boolean available(boolean formal){
        return auth.isEnabled()&&listings.getIfAvailable()!=null&&(!formal||customers.getIfAvailable()!=null);
    }
    static StudioException changed(){return StudioException.conflict("SOURCE_VERSION_CONFLICT","本次需求或原业务来源已变化，请重新核对");}
}
