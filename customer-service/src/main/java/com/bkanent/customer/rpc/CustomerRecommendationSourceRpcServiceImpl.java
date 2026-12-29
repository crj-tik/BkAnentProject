package com.bkanent.customer.rpc;
import com.bkanent.common.a2a.A2aAuthorizationProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.RecommendationSelectionSource;
import com.bkanent.common.listing.RecommendationSelectionSource.*;
import com.bkanent.common.rpc.CustomerRecommendationSourceRpcService;
import com.bkanent.customer.a2a.CustomerMatchRecordService;
import org.apache.dubbo.config.annotation.DubboService;

@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class CustomerRecommendationSourceRpcServiceImpl implements CustomerRecommendationSourceRpcService {
    private final CustomerMatchRecordService records;
    private final A2aAuthorizationProperties auth;
    public CustomerRecommendationSourceRpcServiceImpl(CustomerMatchRecordService records,A2aAuthorizationProperties auth){this.records=records;this.auth=auth;}
    @Override public boolean history(CustomerQuery request,CallerProof proof){
        if(!auth.isEnabled()||request==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        try(var ignored=RecommendationSelectionSource.verify("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_HISTORY,
            request.digest(),request.authorization(),proof,auth.trustedCallerKeys(),auth.authorityKeys())){
            return records.comparisonHistory(request);
        }
    }
    @Override public CustomerCriteria regenerationCriteria(CustomerQuery request,CallerProof proof){
        if(!auth.isEnabled()||request==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        try(var ignored=RecommendationSelectionSource.verify("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_REGENERATION,
                request.digest(),request.authorization(),proof,auth.trustedCallerKeys(),auth.authorityKeys())){
            return records.comparisonRegenerationCriteria(request);
        }
    }
    @Override public CustomerCriteria criteria(CustomerQuery request,CallerProof proof){
        if(!auth.isEnabled()||request==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        try(var ignored=RecommendationSelectionSource.verify("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_RECOMMENDATION_SOURCE,
                request.digest(),request.authorization(),proof,auth.trustedCallerKeys(),auth.authorityKeys())){
            return records.comparisonCriteria(request);
        }
    }
}
