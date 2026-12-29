package com.bkanent.common.rpc;

import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.listing.RecommendationSelectionSource.*;

/** 当前原买方项目推荐的精确条件读取，不是通用客户或历史读取。 */
public interface CustomerRecommendationSourceRpcService {
    CustomerCriteria criteria(CustomerQuery request,CallerProof proof);
    default CustomerCriteria regenerationCriteria(CustomerQuery request,CallerProof proof){
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    default boolean history(CustomerQuery request,CallerProof proof){
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
}
