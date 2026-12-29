package com.bkanent.listing.rpc;
import com.bkanent.common.a2a.A2aAuthorizationProperties;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.common.listing.RecommendationSelectionSource.CandidatesQuery;
import com.bkanent.common.rpc.ListingRecommendationSourceRpcService;
import com.bkanent.listing.source.ListingBuyerMatchSource;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.annotation.DubboService;
import java.util.List;

@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class ListingRecommendationSourceRpcServiceImpl implements ListingRecommendationSourceRpcService {
    private final ListingBuyerMatchSource source;
    private final ListingRagIdentity identity;
    private final A2aAuthorizationProperties auth;
    private final ObjectMapper json;
    public ListingRecommendationSourceRpcServiceImpl(ListingBuyerMatchSource source,ListingRagIdentity identity,A2aAuthorizationProperties auth,ObjectMapper json){
        this.source=source;this.identity=identity;this.auth=auth;this.json=json;
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.listing.comparison.ListingComparisonService reports;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.listing.source.ListingBusinessSourceService businessSources;

    @Override public RecommendationSelectionSource.StudioComparisonReply createStudioComparison(
            RecommendationSelectionSource.StudioComparisonQuery request,CallerProof proof){
        if(!auth.isEnabled()||request==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        try(var ignored=RecommendationSelectionSource.verify("listing-master-service",AuthzRpcOperation.CREATE_LISTING_STUDIO_COMPARISON,
                request.digest(),request.authorization(),proof,auth.trustedCallerKeys(),auth.authorityKeys())){
            AuthzRequestScope.requireOperation("compare.report.create");
            AuthzRequestScope.requireOperation("compare.report.read.own");
            var report=requireReports().createForStudio(request.sources());
            return new RecommendationSelectionSource.StudioComparisonReply(proof.requestId(),report.reportId(),
                report.rulesVersion(),report.createdAt().toString(),report.sources());
        }catch(com.bkanent.listing.comparison.ListingComparisonException failure){
            throw new AuthzException(switch(failure.code()){
                case "SOURCE_VERSION_CONFLICT" -> AuthzErrorCode.CONTEXT_CONFLICT;
                case "INVALID_ARGUMENT" -> AuthzErrorCode.INVALID_ARGUMENT;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        }catch(com.bkanent.listing.source.ListingBusinessApiException failure){
            throw new AuthzException(switch(failure.status().value()){
                case 400 -> AuthzErrorCode.INVALID_ARGUMENT;
                case 401 -> AuthzErrorCode.AUTHENTICATION_REQUIRED;
                case 403 -> AuthzErrorCode.PERMISSION_DENIED;
                case 409 -> AuthzErrorCode.CONTEXT_CONFLICT;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        }
    }

    @Override public RecommendationSelectionSource.HistoryReply history(RecommendationSelectionSource.HistoryQuery request,CallerProof proof){
        if(!auth.isEnabled()||request==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        try(var ignored=RecommendationSelectionSource.verify("listing-master-service",AuthzRpcOperation.CHECK_LISTING_COMPARISON_HISTORY,
                request.digest(),request.authorization(),proof,auth.trustedCallerKeys(),auth.authorityKeys())){
            AuthzRequestScope.requireOperation("compare.report.read.own");
            var observation=request.reportId()!=null
                ?requireReports().history(request.reportId(),request.sources())
                :requireBusinessSources().comparisonHistory(request.sources());
            return new RecommendationSelectionSource.HistoryReply(proof.requestId(),observation);
        }
    }
    private com.bkanent.listing.comparison.ListingComparisonService requireReports(){
        if(reports==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);return reports;
    }
    private com.bkanent.listing.source.ListingBusinessSourceService requireBusinessSources(){
        if(businessSources==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);return businessSources;
    }

    @Override public ListingBuyerMatchRead.Reply candidates(CandidatesQuery request,CallerProof proof){
        if(!auth.isEnabled()||request==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        try(var ignored=RecommendationSelectionSource.verify("listing-master-service",AuthzRpcOperation.READ_LISTING_RECOMMENDATION_CANDIDATES,
                request.digest(),request.authorization(),proof,auth.trustedCallerKeys(),auth.authorityKeys())){
            AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
            if(request.projectKey()!=null){
                AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.read.all")?"customer.read.all":"customer.read");
                AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
            }
            var criteria=json.readTree(request.criteriaJson());
            MatchingHardCriteria.normalizePartial(json,criteria);
            boolean selected=false;for(var region:criteria.path("regionRefs"))if(request.districtCode().equals(region.textValue()))selected=true;
            if(!selected||!MatchingHardCriteria.missing(criteria).isEmpty())throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            var layout=criteria.path("exactLayout");
            var query=new ListingBuyerMatchRead.Query(request.districtCode(),criteria.path("budgetUpperYuan").textValue(),request.cursor(),
                    layout.has("bedrooms")?layout.path("bedrooms").intValue():null,
                    layout.has("livingRooms")?layout.path("livingRooms").intValue():null,List.of(),request.projectKey());
            return source.comparisonCandidates(proof.requestId(),query,()->identity.requireReader(null));
        }catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    }
}
