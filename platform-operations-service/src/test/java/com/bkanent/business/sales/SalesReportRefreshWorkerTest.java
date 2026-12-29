package com.bkanent.business.sales;

import com.bkanent.business.sales.security.SalesReportAccess;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.sales.SalesReportFacts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.bkanent.business.sales.SalesReportModel.*;
import static com.bkanent.business.sales.SalesReportEventTestFixtures.*;
import static org.assertj.core.api.Assertions.*;

class SalesReportRefreshWorkerTest {
    String month="2026-11",scope="a".repeat(64),source="b".repeat(64);
    String projection=UUID.randomUUID().toString(),deal=UUID.randomUUID().toString();
    Key key=new Key(scope,month,"PERSONAL",1,101,null,null);
    record Fixture(JdbcTemplate jdbc,SalesReportRepository repository,DataSourceTransactionManager tx){}
    Fixture fixture()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:sales-event-refresh-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);createTables(jdbc);var tx=new DataSourceTransactionManager(ds);
        var repo=new SalesReportRepository(jdbc,new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS),tx);
        return new Fixture(jdbc,repo,tx);
    }
    SalesReportFacts.Reply facts(boolean cancelled){
        long at=Instant.now().toEpochMilli(),signed=Instant.parse("2026-11-01T00:00:00Z").toEpochMilli();
        var s=new SalesReportFacts.Side("BUYER",101L,701L,11L,21L,"NOT_COMPLETED",null,null,null,null,null,null,true,List.of());
        var f=new SalesReportFacts.Fact(deal,1L,cancelled?2L:1L,1L,signed,"3000000.00",
                cancelled?"CANCELLED":"PENDING_REVIEW",cancelled?"CANCELLED":"NONE",cancelled?UUID.nameUUIDFromBytes(deal.getBytes()).toString():null,
                cancelled?at:null,null,null,false,List.of(s),true,true,true,null);
        return SalesReportFacts.complete(month,source,"c".repeat(64),List.of(f),at,List.of()).registered(projection);
    }
    private Snapshot generate(Fixture f,Key k,SalesReportFacts.Reply facts,boolean bind,String ref){
        return f.repository.lock(k,()->{
            Long org="COMPANY".equals(k.scope())?null:"STORE".equals(k.scope())?k.storeOrg():11L;
            Long store="COMPANY".equals(k.scope())?null:"STORE".equals(k.scope())?k.storeBusiness():21L;
            var values=SalesReportCalculator.calculate(k.month(),k.scope(),k.ref(),org,store,facts.facts(),facts.unknownReasons());
            var snapshot=f.repository.publish(k,"PERSONAL".equals(k.scope())?"11":null,SalesReportCalculator.periodWatermark(facts,values),Instant.ofEpochMilli(facts.observedAtMs()),values);
            if(bind)f.repository.bindProjection(k,ref,source,org,store,Instant.now().toEpochMilli());
            return snapshot;
        });
    }
    private SalesBusinessEvent.Event event(SalesBusinessEvent.Kind kind){
        return SalesReportEventTestFixtures.event(kind,1L,List.of(month),
                List.of(SalesBusinessEvent.companyRoute(1),SalesBusinessEvent.personalRoute(1,101)));
    }
    interface Read{SalesReportAccess.RegisteredRead run(String ref,String scope,String month);}
    private SalesReportAccess access(Read read){
        return new SalesReportAccess(){
            public SalesReportScopeReceipt authorize(String m,SalesReportScopeReceipt.Scope type){throw new AssertionError("后台不能调用用户权限");}
            public SalesReportFacts.Reply read(SalesReportScopeReceipt ignored){throw new AssertionError("后台不能构造用户短票");}
            public RegisteredRead readRegistered(String ref,String key,String m){
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return read.run(ref,key,m);
            }
        };
    }
    private static SalesReportAccess.RegisteredRead admitted(SalesReportFacts.Reply reply){
        return new SalesReportAccess.RegisteredRead(reply,Instant.now().plusSeconds(120).getEpochSecond());
    }
    @Test
    void durableSignedConsumerOnlyRegisteredOriginalPeriodAndExactRoutesNoVersionOnReplay()throws Exception{
        var f=fixture();var one=generate(f,key,facts(false),true,projection);
        var absent=new Key("d".repeat(64),month,"PERSONAL",1,101,null,null);
        var unrelated=new Key("e".repeat(64),month,"PERSONAL",1,102,null,null);
        var otherCompany=new Key("f".repeat(64),month,"PERSONAL",2,101,null,null);
        var otherMonth=new Key("1".repeat(64),"2026-12","PERSONAL",1,101,null,null);
        generate(f,absent,facts(false),false,UUID.randomUUID().toString());
        generate(f,unrelated,facts(false),true,UUID.randomUUID().toString());
        generate(f,otherCompany,facts(false),true,UUID.randomUUID().toString());
        generate(f,otherMonth,facts(false),true,UUID.randomUUID().toString());
        var changed=facts(true);var calls=new AtomicInteger();var kicks=new AtomicInteger();
        var worker=new SalesReportRefreshWorker(access((r,s,m)->{
            assertThat(r).isEqualTo(projection);assertThat(s).isEqualTo(source);assertThat(m).isEqualTo(month);
            calls.incrementAndGet();return admitted(changed);
        }),f.repository);
        f.jdbc.update("UPDATE business_sales_report_refresh SET next_refresh_ms=0"); // 旧定时到期无效，不填新待办。
        worker.refreshDue();assertThat(calls.get()).isZero();
        var event=event(SalesBusinessEvent.Kind.CANCELLED);
        Runnable kick=()->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_event_inbox",Integer.class)).isPositive();
            kicks.incrementAndGet();
        };
        assertThat(receive(f.repository,event,kick)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(kicks.get()).isEqualTo(1);assertThat(f.repository.eventEpoch(key)).isEqualTo(1);
        worker.refreshDue();var two=f.repository.latest(key).snapshot();
        assertThat(two.version()).isEqualTo(2);assertThat(two.metrics().signedCount()).isZero();
        assertThat(two.previousReportRef()).isEqualTo(one.reportId());assertThat(f.repository.version(key,1)).isEqualTo(one);
        for(var k:List.of(absent,unrelated,otherCompany,otherMonth))assertThat(f.repository.headVersion(k)).isEqualTo(1);
        assertThat(receive(f.repository,event,kick)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        worker.refreshDue();assertThat(calls.get()).isEqualTo(1);
        assertThat(f.repository.eventEpoch(key)).isEqualTo(1);
        // 同一事件ID即使由真实来源签名，业务内容变更也不能作为另一次动作。
        var conflict=sign(SalesBusinessEvent.unsigned(event.kind(),event.companyId(),event.factRef(),event.months(),
                event.routingKeys(),event.recordedAtMs()+1));
        assertThat(receive(f.repository,conflict,kick)).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        var validOther=event(SalesBusinessEvent.Kind.TRANSFER_VOIDED);
        var unsigned=SalesBusinessEvent.unsigned(validOther.kind(),validOther.companyId(),validOther.factRef(),validOther.months(),
                validOther.routingKeys(),validOther.recordedAtMs());
        assertThat(receive(f.repository,unsigned,kick)).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        var wrongTopic=message(validOther);wrongTopic.setTopic("unrelated-topic");
        assertThat(consumer(f.repository,kick,Instant.now().toEpochMilli()).consumeMessage(List.of(wrongTopic),null))
                .isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        var unknownField=message(validOther);
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(unknownField.getBody());
        tree.put("unexpected","unsupported");unknownField.setBody(JSON.writeValueAsBytes(tree));
        assertThat(consumer(f.repository,kick,Instant.now().toEpochMilli()).consumeMessage(List.of(unknownField),null))
                .isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        var secondSigner=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var original=SalesBusinessEvent.unsigned(event.kind(),event.companyId(),event.factRef(),event.months(),event.routingKeys(),event.recordedAtMs());
        var resigned=SalesBusinessEvent.sign(original,"other-trusted-key",secondSigner.getPrivate());
        var rotated=new SalesReportEventConsumer(f.repository,JSON,Map.of(KEY,SIGNER.getPublic(),"other-trusted-key",secondSigner.getPublic()),
                java.time.Clock.systemUTC(),kick);
        assertThat(rotated.consumeMessage(List.of(message(resigned)),null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(f.repository.eventEpoch(key)).isEqualTo(1);
        // 真实迟到另一事件只需取现态，同水位不新增版本。
        assertThat(receive(f.repository,validOther,kick)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        worker.refreshDue();assertThat(f.repository.headVersion(key)).isEqualTo(2);
        assertThat(calls.get()).isEqualTo(2);assertThat(f.repository.eventEpoch(key)).isEqualTo(2);
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_event_task",Long.class)).isEqualTo(1L);
        System.out.println("SALES32_EVENT_DURABLE_ACK_EXACT_SCOPE_REPLAY_NO_OLD_SCAN_OK");
    }

    @Test
    void eventArrivalAndAuthorizedClassificationChangeCannotBeOverwrittenByInflightWorker()throws Exception{
        var f=fixture();generate(f,key,facts(false),true,projection);
        assertThat(receive(f.repository,event(SalesBusinessEvent.Kind.CANCELLED),()->{})).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var worker=new SalesReportRefreshWorker(access((r,s,m)->{
            assertThat(r).isEqualTo(projection);entered.countDown();
            try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("等待超时");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
            return admitted(facts(true));
        }),f.repository);
        var pool=Executors.newSingleThreadExecutor();
        try{
            var work=pool.submit(worker::refreshDue);assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            assertThat(f.repository.claimDue(Instant.now().toEpochMilli(),4)).isEmpty();
            assertThat(receive(f.repository,event(SalesBusinessEvent.Kind.TRANSFER_VOIDED),()->{})).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
            String anotherProjection=UUID.randomUUID().toString();
            var newer=f.repository.lock(key,()->{
                var snapshot=f.repository.publish(key,"12","f".repeat(64),Instant.now(),
                        new Calculated(new Metrics(2L,"6000000.00",0L,"0.00","0.00","0.00","0.00"),null,null,List.of(),List.of()));
                f.repository.bindProjection(key,anotherProjection,"e".repeat(64),12L,22L,Instant.now().toEpochMilli());
                return snapshot;
            });
            release.countDown();work.get(10,TimeUnit.SECONDS);
            assertThat(f.repository.latest(key).snapshot()).isEqualTo(newer);
            assertThat(f.jdbc.queryForObject("SELECT projection_ref FROM business_sales_report_refresh",String.class)).isEqualTo(anotherProjection);
            var next=new SalesReportRefreshWorker(access((r,s,m)->{
                assertThat(r).isEqualTo(anotherProjection);assertThat(s).isEqualTo("e".repeat(64));return admitted(facts(true));
            }),f.repository);
            next.refreshDue();
            assertThat(f.repository.latest(key).snapshot().currentStoreRef()).isEqualTo("12");
            assertThat(f.jdbc.queryForObject("SELECT processed_generation FROM business_sales_report_event_task",Long.class)).isEqualTo(2L);
        }finally{release.countDown();pool.shutdownNow();}
        System.out.println("SALES32_EVENT_INFLIGHT_NEW_SOURCE_AND_CLASSIFICATION_RETRY_OK");
    }
    @Test void failedProofAndExpiredLeaseRecoverWithoutNewReportOrFakeZero()throws Exception{
        var f=fixture();var one=generate(f,key,facts(false),true,projection);
        assertThat(receive(f.repository,event(SalesBusinessEvent.Kind.CANCELLED),()->{})).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        var sourceFailure=new AtomicInteger();
        var worker=new SalesReportRefreshWorker(access((r,s,m)->{
            int no=sourceFailure.getAndIncrement();
            if(no==0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if(no==1)return new SalesReportAccess.RegisteredRead(facts(true),Instant.now().minusSeconds(1).getEpochSecond());
            return admitted(facts(true));
        }),f.repository);
        worker.refreshDue();
        assertThat(f.repository.latest(key).snapshot()).isEqualTo(one);
        assertThat(f.jdbc.queryForObject("SELECT last_check_state FROM business_sales_report_event_task",String.class)).isEqualTo("SOURCE_UNAVAILABLE");
        worker.refreshDue();assertThat(sourceFailure.get()).isEqualTo(1);
        f.jdbc.update("UPDATE business_sales_report_event_task SET next_due_ms=0");worker.refreshDue(); // 合成时钟推进重试。
        assertThat(f.repository.latest(key).snapshot()).isEqualTo(one);
        f.jdbc.update("UPDATE business_sales_report_event_task SET next_due_ms=0");
        var abandoned=f.repository.claimDue(Instant.now().toEpochMilli(),1).get(0);
        assertThat(f.repository.claimDue(Instant.now().toEpochMilli(),1)).isEmpty();
        f.jdbc.update("UPDATE business_sales_report_event_task SET lease_until_ms=0 WHERE lease_token=?",abandoned.leaseToken());
        var restarted=new SalesReportRepository(f.jdbc,new ObjectMapper().findAndRegisterModules(),f.tx);
        var revived=new SalesReportRefreshWorker(access((r,s,m)->admitted(facts(true))),restarted);
        revived.refreshDue();assertThat(restarted.headVersion(key)).isEqualTo(2);
        assertThat(restarted.version(key,1)).isEqualTo(one);
        assertThat(f.jdbc.queryForObject("SELECT processed_generation FROM business_sales_report_event_task",Long.class)).isEqualTo(1L);
        System.out.println("SALES32_EVENT_SOURCE_LOSS_PROOF_EXPIRY_LEASE_RECOVERY_OK");
    }
    @Test void fanoutPagesExactStoreCompanyAndOutOfOrderReceiptGeneration()throws Exception{
        var f=fixture();
        var storeA=new Key("3".repeat(64),month,"STORE",1,11,11L,21L);
        var storeB=new Key("4".repeat(64),month,"STORE",1,12,12L,22L);
        var company=new Key("5".repeat(64),month,"COMPANY",1,1,null,null);
        var nextPeriod=new Key("6".repeat(64),"2026-12","PERSONAL",1,101,null,null);
        for(var k:List.of(storeA,storeB,company,key,nextPeriod))generate(f,k,facts(false),true,k==key?projection:UUID.randomUUID().toString());
        var routes=List.of(SalesBusinessEvent.companyRoute(1),SalesBusinessEvent.storeRoute(1,11,21),SalesBusinessEvent.personalRoute(1,101));
        var first=SalesReportEventTestFixtures.event(SalesBusinessEvent.Kind.SIGNED,1,List.of(month),routes);
        var second=SalesReportEventTestFixtures.event(SalesBusinessEvent.Kind.TRANSFER_VOIDED,1,List.of(month,"2026-12"),routes);
        long now=Instant.now().toEpochMilli();
        assertThat(consumer(f.repository,()->{},now+1).consumeMessage(List.of(message(first)),null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(consumer(f.repository,()->{},now).consumeMessage(List.of(message(second)),null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(f.repository.eventEpoch(key)).isEqualTo(2);
        assertThat(f.repository.fanoutEvents(now,1,1)).isEqualTo(1); // 一个有界游标页。
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_event_inbox WHERE state='DONE'",Integer.class)).isZero();
        for(int i=0;i<20;i++)f.repository.fanoutEvents(now,1,1);
        assertThat(f.jdbc.queryForList("SELECT scope_key FROM business_sales_report_event_task ORDER BY scope_key",String.class))
                .containsExactlyInAnyOrder(storeA.value(),company.value(),key.value(),nextPeriod.value());
        assertThat(f.jdbc.queryForObject("SELECT requested_generation FROM business_sales_report_event_task WHERE scope_key=?",Long.class,key.value())).isEqualTo(2L);
        assertThat(f.jdbc.queryForObject("SELECT requested_generation FROM business_sales_report_event_task WHERE scope_key=?",Long.class,nextPeriod.value())).isEqualTo(1L);
        System.out.println("SALES32_EVENT_BOUNDED_FANOUT_ORIGINAL_MONTH_ROUTING_OUT_OF_ORDER_OK");
    }

    @Test void transactionFailureDoesNotAckAndPartialBatchReplayIsExact()throws Exception {
        var f=fixture();var alpha=event(SalesBusinessEvent.Kind.SIGNED);
        var beta=SalesReportEventTestFixtures.event(SalesBusinessEvent.Kind.TRANSFER_VOIDED,1,List.of(month,"2026-12"),
                List.of(SalesBusinessEvent.companyRoute(1),SalesBusinessEvent.personalRoute(1,101)));
        var kick=new AtomicInteger();
        var listener=consumer(f.repository,kick::incrementAndGet,Instant.now().toEpochMilli());
        // 合成数据库故障在第二原月注入，回滚整条消息的第一原月水位及收件行。前一条已提交不被重复写。
        f.jdbc.execute("ALTER TABLE business_sales_report_event_clock ADD CONSTRAINT inject_failure CHECK(business_month<>'2026-12')");
        assertThat(listener.consumeMessage(List.of(message(alpha),message(beta)),null)).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        assertThat(kick.get()).isEqualTo(1);assertThat(f.repository.eventEpoch(key)).isEqualTo(1);
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_event_inbox",Integer.class)).isEqualTo(1);
        f.jdbc.execute("ALTER TABLE business_sales_report_event_clock DROP CONSTRAINT inject_failure");
        assertThat(listener.consumeMessage(List.of(message(alpha),message(beta)),null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(f.repository.eventEpoch(key)).isEqualTo(2);
        assertThat(f.jdbc.queryForObject("SELECT generation FROM business_sales_report_event_clock WHERE business_month='2026-12'",Long.class)).isEqualTo(1L);
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_event_inbox",Integer.class)).isEqualTo(2);
        System.out.println("SALES32_EVENT_DURABLE_PARTIAL_BATCH_DB_ROLLBACK_REDELIVERY_OK");
    }
    @Test void completedOriginalPeriodRefundEventCumulativeDeliveryAndRestartPreserveEachReport()throws Exception{
        var f=fixture();String originalMonth="2026-12";
        var originalKey=new Key("7".repeat(64),originalMonth,"PERSONAL",1,101,null,null);
        var storeKey=new Key("8".repeat(64),originalMonth,"STORE",1,11,11L,21L);
        var companyKey=new Key("9".repeat(64),originalMonth,"COMPANY",1,1,null,null);
        var unrelatedStore=new Key("d".repeat(64),originalMonth,"STORE",1,12,12L,22L);
        var unrelatedCompany=new Key("e".repeat(64),originalMonth,"PERSONAL",2,101,null,null);
        var unregistered=new Key("f".repeat(64),originalMonth,"PERSONAL",1,101,null,null);
        var signingMonth=new Key("0".repeat(64),"2026-11","PERSONAL",1,101,null,null);
        var actualRefundMonth=new Key("1".repeat(64),"2027-01","PERSONAL",1,101,null,null);
        var keys=List.of(originalKey,storeKey,companyKey);
        var unaffected=List.of(unrelatedStore,unrelatedCompany,unregistered,signingMonth,actualRefundMonth);
        var refs=new HashMap<Key,String>();var byRef=new HashMap<String,Key>();
        for(var k:java.util.stream.Stream.concat(keys.stream(),unaffected.stream()).toList()){
            String ref=UUID.randomUUID().toString();refs.put(k,ref);byRef.put(ref,k);
            generate(f,k,refundFacts(k.month(),ref,List.of()),!k.equals(unregistered),ref);
        }
        long originalConfirmation=Instant.parse("2026-12-01T08:00:00Z").toEpochMilli();
        var one=new SalesReportFacts.RefundRef(UUID.randomUUID().toString(),UUID.randomUUID().toString(),3,"11.20",originalConfirmation+1);
        var two=new SalesReportFacts.RefundRef(UUID.randomUUID().toString(),UUID.randomUUID().toString(),3,"8.30",originalConfirmation+2);
        var source=new AtomicReference<List<SalesReportFacts.RefundRef>>(List.of());
        var calls=new AtomicInteger();
        var access=access((ref,s,m)->{
            assertThat(keys).contains(byRef.get(ref));assertThat(m).isEqualTo(originalMonth);
            calls.incrementAndGet();return admitted(refundFacts(m,ref,source.get()));
        });
        var worker=new SalesReportRefreshWorker(access,f.repository);
        worker.refreshDue();assertThat(calls.get()).isZero();
        var routes=List.of(SalesBusinessEvent.companyRoute(1),SalesBusinessEvent.storeRoute(1,11,21),SalesBusinessEvent.personalRoute(1,101));
        var event1=sign(SalesBusinessEvent.unsigned(SalesBusinessEvent.Kind.COMMISSION_REFUNDED,1,one.confirmationRef(),List.of(originalMonth),routes,one.confirmedAtMs()));
        var event2=sign(SalesBusinessEvent.unsigned(SalesBusinessEvent.Kind.COMMISSION_REFUNDED,1,two.confirmationRef(),List.of(originalMonth),routes,two.confirmedAtMs()));
        source.set(List.of(one));
        assertThat(receive(f.repository,event1,()->{})).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        worker.refreshDue();
        for(var k:keys){
            var current=f.repository.latest(k).snapshot();
            assertThat(current.metrics().grossConfirmedCommissionYuan()).isEqualTo("100.00");
            assertThat(current.metrics().confirmedRefundYuan()).isEqualTo("11.20");
            assertThat(current.metrics().netConfirmedCommissionYuan()).isEqualTo("88.80");
            assertThat(current.changeRefs().get(0).confirmedRefundRefs()).extracting(ConfirmedRefundRef::confirmationRef).containsExactly(one.confirmationRef());
        }
        // 退第二次的有效事件先持久收件；重复第一次不会改变原事件代号。
        source.set(List.of(two,one));
        assertThat(receive(f.repository,event2,()->{})).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(receive(f.repository,event1,()->{})).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        // 模拟消费进程重启，使用原耐久数据库与后续实际源，而非消息直接求和。
        var restarted=new SalesReportRepository(f.jdbc,new ObjectMapper().findAndRegisterModules(),f.tx);
        new SalesReportRefreshWorker(access,restarted).refreshDue();
        for(var k:keys){
            var current=restarted.latest(k).snapshot();
            assertThat(current.version()).isEqualTo(3);
            assertThat(current.metrics().confirmedRefundYuan()).isEqualTo("19.50");
            assertThat(current.metrics().confirmedCommissionYuan()).isEqualTo("80.50");
            assertThat(current.changeRefs().get(0).confirmedRefundRefs()).extracting(ConfirmedRefundRef::confirmationRef)
                    .containsExactlyInAnyOrder(one.confirmationRef(),two.confirmationRef());
            assertThat(restarted.version(k,1).metrics().confirmedCommissionYuan()).isEqualTo("100.00");
            assertThat(restarted.version(k,2).metrics().confirmedCommissionYuan()).isEqualTo("88.80");
        }
        for(var k:unaffected)assertThat(restarted.headVersion(k)).isEqualTo(1);
        int prior=calls.get();assertThat(receive(restarted,event2,()->{})).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        new SalesReportRefreshWorker(access,restarted).refreshDue();assertThat(calls.get()).isEqualTo(prior);
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_event_inbox",Long.class)).isEqualTo(2L);
        System.out.println("SALES35_CONFIRMED_REFUND_DURABLE_ORIGINAL_SCOPE_CUMULATIVE_REPLAY_RESTART_HISTORY_OK");
    }
    private SalesReportFacts.Reply refundFacts(String month,String ref,List<SalesReportFacts.RefundRef> refunds){
        long signed=Instant.parse("2026-11-01T00:00:00Z").toEpochMilli();
        long completed=Instant.parse("2026-12-01T00:00:00Z").toEpochMilli();
        long confirmed=Instant.parse("2026-12-01T08:00:00Z").toEpochMilli();
        var side=new SalesReportFacts.Side("BUYER",101L,701L,11L,21L,"CONFIRMED",
                UUID.nameUUIDFromBytes(("fee:"+deal).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),2L,"100.00",confirmed,
                UUID.nameUUIDFromBytes(("confirmed:"+deal).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),"c".repeat(64),true,refunds);
        var fact=new SalesReportFacts.Fact(deal,1,3,1,signed,"5000.00","APPROVED","NONE",null,null,
                UUID.nameUUIDFromBytes(("complete:"+deal).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),completed,false,List.of(side),true,true,true,null);
        return SalesReportFacts.complete(month,source,"c".repeat(64),List.of(fact),Instant.now().toEpochMilli(),List.of()).registered(ref);
    }
}
