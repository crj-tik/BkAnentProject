package com.bkanent.businessreview.security;
import com.bkanent.common.authz.*;
import java.time.Clock;
import java.util.*;

/** 单线程仅一次已核准复盘委托。不开AuthzRequestScope、不伪造HTTP原请求。 */
public final class ScopedReviewExecutionScope implements AutoCloseable {
    private static final ThreadLocal<ScopedReviewExecutionScope> CURRENT=new ThreadLocal<>();
    private final ReviewScopedDelegation.ScopeReceipt receipt;
    private final ReviewScopedDelegation.Intent intent;
    private final Clock clock;
    private ScopedReviewExecutionScope(ReviewScopedDelegation.Intent intent,ReviewScopedDelegation.ScopeReceipt receipt,Clock clock){
        if(CURRENT.get()!=null)throw denied();
        this.intent=intent;this.receipt=receipt;this.clock=clock;receipt.requireLive(clock.instant());CURRENT.set(this);
    }
    // 仅同包完成双签和真实Auth短票独立验签的受限执行器调用。
    static ScopedReviewExecutionScope open(ReviewScopedDelegation.Intent intent,ReviewScopedDelegation.ScopeReceipt receipt,Clock clock){
        return new ScopedReviewExecutionScope(intent,receipt,clock);
    }
    public static boolean active(){return CURRENT.get()!=null;}
    private static ScopedReviewExecutionScope require(){
        var scope=CURRENT.get();if(scope==null)throw denied();scope.receipt.requireLive(scope.clock.instant());return scope;
    }
    public static TrustedStoreScopePort.StoreScope store(Long requested,String operation){
        var scope=require();var r=scope.receipt;
        if(!scope.intent.operation().equals(operation)||!r.operation().equals(operation)||(requested!=null&&requested!=r.storeBusiness()))throw denied();
        // 仅现行本域月报读前置已经独立Auth确认；其它操作不进入本次作用域。
        return new TrustedStoreScopePort.StoreScope(r.actor(),r.storeBusiness(),Set.of(operation,ReviewScopedDelegation.REPORT),
                r.permissionRevision(),r.company(),r.storeOrg());
    }
    public static long members(TrustedStoreScopePort.StoreScope current,String operation,Set<Long> owners){
        var scope=require();var r=scope.receipt;
        if(!store(current.storeId(),operation).equals(current)||owners==null||owners.isEmpty()||owners.size()>12
                ||!r.members().stream().map(ReviewAssigneeScopeReceipt.Member::actorId).collect(java.util.stream.Collectors.toSet()).containsAll(owners))
            throw denied();
        return r.expiresAtEpochSecond();
    }
    public static void requirePlanOwner(String reviewId,Long createdByActor){
        var scope=require();if(!scope.intent.reviewId().equals(reviewId)||createdByActor==null||createdByActor!=scope.receipt.actor())throw denied();
    }
    @Override public void close(){if(CURRENT.get()!=this)throw denied();CURRENT.remove();}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
