package com.bkanent.businessreview.security;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ReviewScopedDelegationRpcService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;

/** 默认未装配Executor时拒绝，无任意代理或降级入口。 */
@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class ScopedReviewDelegationRpcProvider implements ReviewScopedDelegationRpcService {
    private final ObjectProvider<ScopedReviewDelegationExecutor> executor;
    public ScopedReviewDelegationRpcProvider(ObjectProvider<ScopedReviewDelegationExecutor> executor){this.executor=executor;}
    private ScopedReviewDelegationExecutor require(){var actual=executor.getIfAvailable();if(actual==null)
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);return actual;}
    @Override public Reply prepare(ReviewScopedDelegation.Admission admission,byte[] body){return require().prepare(admission,body);}
    @Override public Reply confirm(ReviewScopedDelegation.Admission admission,byte[] body){return require().confirm(admission,body);}
}
