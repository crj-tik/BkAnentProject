package com.bkanent.business.sales;

import com.bkanent.business.sales.security.SalesReportAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Instant;

/** 后台每次只消费真实事件触发的有界待办；绝不保存/伪造用户短票或枚举未授权的新范围。 */
@Component
@ConditionalOnProperty(prefix="platform-operations.sales",name="enabled",havingValue="true")
public class SalesReportRefreshWorker {
    private final SalesReportAccess access;
    private final SalesReportRepository repository;
    private final java.util.concurrent.atomic.AtomicBoolean draining=new java.util.concurrent.atomic.AtomicBoolean();
    public SalesReportRefreshWorker(SalesReportAccess access,SalesReportRepository repository){
        this.access=access;this.repository=repository;
    }

    @Scheduled(fixedDelayString="${platform-operations.sales.queue-delay-ms:1000}")
    public void refreshDue(){
        if(!draining.compareAndSet(false,true))return;
        try{drain();}finally{draining.set(false);}
    }
    private void drain(){
        // 单轮最多4笔，远程读有专用短证明和超时，跨域网络不持本地写锁。
        // 空队列不访问报告事实。分页入队后只领取事件待办。
        repository.fanoutEvents(Instant.now().toEpochMilli(),4,40);
        for(var claim:repository.claimDue(Instant.now().toEpochMilli(),4)){
            try{
                if(Instant.now().toEpochMilli()>=claim.leaseUntilMs())continue;
                var admitted=access.readRegistered(claim.projectionRef(),claim.sourceScopeKey(),claim.key().month());
                var values=SalesReportCalculator.calculate(claim.key().month(),claim.key().scope(),claim.key().ref(),
                        claim.classificationOrg(),claim.classificationStore(),admitted.facts().facts(),admitted.facts().unknownReasons());
                boolean committed=repository.lockExisting(claim.key(),()->{
                    long now=Instant.now().toEpochMilli();
                    if(!repository.claimCurrent(claim,now))return false;
                    requireFresh(admitted);
                    String store="PERSONAL".equals(claim.key().scope())&&claim.classificationOrg()!=null
                            ?claim.classificationOrg().toString():null;
                    repository.publish(claim.key(),store,SalesReportCalculator.periodWatermark(admitted.facts(),values),
                            Instant.ofEpochMilli(admitted.facts().observedAtMs()),values);
                    requireFresh(admitted);
                    repository.finishClaim(claim,Instant.now().toEpochMilli(),true);
                    return true;
                });
                if(!committed)repository.releaseClaim(claim,Instant.now().toEpochMilli());
            }catch(RuntimeException failure){
                // 保留旧版与真实水位，短证明失效/源不可用不生成假零或替代报告；下轮有界重试。
                repository.finishClaim(claim,Instant.now().toEpochMilli(),false);
            }
        }
    }
    private static void requireFresh(SalesReportAccess.RegisteredRead admitted){
        if(Instant.now().getEpochSecond()>=admitted.expiresAtEpochSecond())
            throw new IllegalStateException("销售报告自动复核证明已失效");
    }
}
