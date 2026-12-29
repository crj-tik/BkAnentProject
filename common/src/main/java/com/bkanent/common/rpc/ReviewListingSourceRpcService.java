package com.bkanent.common.rpc;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.ReviewListingSourceScope;
import com.bkanent.common.sales.ReviewListingSourceFacts;
/** 本店已发布月报来源只读核验，不提供原交易或后台登记读写入口。 */
public interface ReviewListingSourceRpcService {
    ReviewListingSourceFacts.Summary read(ReviewListingSourceScope.Receipt scope,CallerProof proof);
}
