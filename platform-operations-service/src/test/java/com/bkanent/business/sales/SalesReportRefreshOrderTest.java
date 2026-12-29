package com.bkanent.business.sales;

import com.bkanent.business.sales.security.SalesReportAccess;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.sales.SalesReportFacts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SalesReportRefreshOrderTest {
    private static final String MONTH="2026-11";
    private static String uuid(String ref){return java.util.UUID.nameUUIDFromBytes(ref.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();}
    private static SalesReportFacts.Reply facts(boolean cancelled,long observed) {
        String deal=uuid("deal");
        var s=new SalesReportFacts.Side("BUYER",101L,701L,11L,21L,"NOT_COMPLETED",null,null,null,null,null,null,true,List.of());
        var f=new SalesReportFacts.Fact(deal,1L,cancelled?2L:1L,1L,
                Instant.parse("2026-11-01T00:00:00Z").toEpochMilli(),"3200000.00",
                cancelled?"CANCELLED":"PENDING_REVIEW",cancelled?"CANCELLED":"NONE",cancelled?uuid("cancel"):null,
                cancelled?observed:null,null,null,false,List.of(s),true,true,true,null);
        return SalesReportFacts.complete(MONTH,"a".repeat(64),"b".repeat(64),List.of(f),observed,List.of()).registered(uuid("projection"));
    }
    private static SalesReportScopeReceipt scope(){
        // 只控制调用顺序的试验替身；真实作用域/签名入口另由三域联验覆盖。
        var scope=mock(SalesReportScopeReceipt.class);
        when(scope.target()).thenReturn(new SalesReportScopeReceipt.Target(MONTH,SalesReportScopeReceipt.Scope.PERSONAL));
        when(scope.actor()).thenReturn(101L);when(scope.company()).thenReturn(1L);
        when(scope.storeOrg()).thenReturn(11L);when(scope.storeBusiness()).thenReturn(21L);
        when(scope.expiresAtEpochSecond()).thenReturn(Instant.now().plusSeconds(120).getEpochSecond());
        return scope;
    }
    private static SalesReportRepository storage() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:sales-report-order-"+java.util.UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        SalesReportEventTestFixtures.createTables(jdbc);
        return new SalesReportRepository(jdbc,new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS),
                new DataSourceTransactionManager(ds));
    }
    @Test
    void delayedOldSourceCannotOverwriteNewVersionAndReadBackSameKeyIsExact() throws Exception {
        var scope=scope();var repo=storage();
        long at=Instant.now().toEpochMilli();
        var old=facts(false,at);var latest=facts(true,at+1);
        var oldInFlight=new CountDownLatch(1);var releaseOld=new CountDownLatch(1);
        var reads=new AtomicInteger();
        var access=new SalesReportAccess(){
            public SalesReportScopeReceipt authorize(String period,SalesReportScopeReceipt.Scope target){
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();return scope;
            }
            public RegisteredRead readRegistered(String ref,String key,String month){throw new AssertionError("本测试无后台");}
            public SalesReportFacts.Reply read(SalesReportScopeReceipt ignored){
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                if(reads.getAndIncrement()==0){
                    oldInFlight.countDown();
                    try{if(!releaseOld.await(10,TimeUnit.SECONDS))throw new AssertionError("等待超时");}
                    catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
                    return old;
                }
                return latest;
            }
        };
        var service=new SalesReportService(access,repo);
        var pool=Executors.newSingleThreadExecutor();
        try{
            var delayed=pool.submit(()->service.refresh(MONTH,SalesReportScopeReceipt.Scope.PERSONAL,new SalesReportModel.Refresh("old-key")));
            assertThat(oldInFlight.await(10,TimeUnit.SECONDS)).isTrue();
            var current=service.refresh(MONTH,SalesReportScopeReceipt.Scope.PERSONAL,new SalesReportModel.Refresh("new-key"));
            assertThat(current.metrics().signedCount()).isZero();
            releaseOld.countDown();
            var late=delayed.get(10,TimeUnit.SECONDS);
            assertThat(late.reportId()).isEqualTo(current.reportId());assertThat(late.metrics().signedCount()).isZero();
            assertThat(reads.get()).isEqualTo(3);
            assertThat(service.refresh(MONTH,SalesReportScopeReceipt.Scope.PERSONAL,new SalesReportModel.Refresh("old-key"))).isEqualTo(current);
            assertThat(reads.get()).isEqualTo(3);
            assertThat(service.versions(MONTH,SalesReportScopeReceipt.Scope.PERSONAL,null,20).items()).containsExactly(current);
        }finally{releaseOld.countDown();pool.shutdownNow();}
    }

    @Test void incomingEventDuringFirstReadRechecksBeforeBindingNewScope()throws Exception {
        var scope=scope();var repo=storage();long at=Instant.now().toEpochMilli();
        var old=facts(false,at);var latest=facts(true,at+1);
        var oldInFlight=new CountDownLatch(1);var releaseOld=new CountDownLatch(1);var reads=new AtomicInteger();
        var access=new SalesReportAccess(){
            public SalesReportScopeReceipt authorize(String period,SalesReportScopeReceipt.Scope target){return scope;}
            public RegisteredRead readRegistered(String ref,String key,String month){throw new AssertionError("未登记的报告不能被后台读取");}
            public SalesReportFacts.Reply read(SalesReportScopeReceipt ignored){
                if(reads.getAndIncrement()==0){
                    oldInFlight.countDown();
                    try{if(!releaseOld.await(10,TimeUnit.SECONDS))throw new AssertionError("等待超时");}
                    catch(InterruptedException e){throw new AssertionError(e);}
                    return old;
                }return latest;
            }
        };
        var service=new SalesReportService(access,repo);
        var pool=Executors.newSingleThreadExecutor();
        try{
            var delayed=pool.submit(()->service.current(MONTH,SalesReportScopeReceipt.Scope.PERSONAL));
            assertThat(oldInFlight.await(10,TimeUnit.SECONDS)).isTrue();
            var event=SalesReportEventTestFixtures.event(com.bkanent.common.sales.SalesBusinessEvent.Kind.CANCELLED,1L,List.of(MONTH),
                    List.of(com.bkanent.common.sales.SalesBusinessEvent.companyRoute(1),com.bkanent.common.sales.SalesBusinessEvent.personalRoute(1,101)));
            assertThat(SalesReportEventTestFixtures.receive(repo,event,()->{})).isEqualTo(org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
            // 该范围尚未登记，事件已消费也不能让迟到的首次旧读取成为最新报告。
            new SalesReportRefreshWorker(access,repo).refreshDue();
            releaseOld.countDown();var first=delayed.get(10,TimeUnit.SECONDS);
            assertThat(reads.get()).isEqualTo(2);assertThat(first.metrics().signedCount()).isZero();assertThat(first.version()).isEqualTo(1);
            assertThat(service.versions(MONTH,SalesReportScopeReceipt.Scope.PERSONAL,null,20).items()).containsExactly(first);
        }finally{releaseOld.countDown();pool.shutdownNow();}
        System.out.println("SALES32_EVENT_NEW_REGISTRATION_CONCURRENT_SOURCE_RECHECK_OK");
    }
}
