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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.bkanent.business.sales.SalesReportModel.*;
import static org.assertj.core.api.Assertions.*;

class SalesReportRefreshWorkerTest {
    String month="2026-11",scope="a".repeat(64),source="b".repeat(64);
    String projection=UUID.randomUUID().toString(),deal=UUID.randomUUID().toString();
    Key key=new Key(scope,month,"PERSONAL",1,101,null,null);
    record Fixture(JdbcTemplate jdbc,SalesReportRepository repository){}
    Fixture fixture()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:sales-refresh-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        String ddl=Files.readString(Path.of("..","sql","migrations","20261228_platform_sales_report_versions.sql"))
                .replaceAll("(?i) CHARACTER SET ascii COLLATE ascii_bin","").replaceAll("(?i) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
        for(String statement:ddl.split(";"))if(!statement.isBlank())jdbc.execute(statement);
        var repo=new SalesReportRepository(jdbc,new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS),
                new DataSourceTransactionManager(ds));
        return new Fixture(jdbc,repo);
    }
    SalesReportFacts.Reply facts(boolean cancelled){
        long at=Instant.now().toEpochMilli(),signed=Instant.parse("2026-11-01T00:00:00Z").toEpochMilli();
        var s=new SalesReportFacts.Side("BUYER",101L,701L,11L,21L,"NOT_COMPLETED",null,null,null,null,null,null,true);
        var f=new SalesReportFacts.Fact(deal,1L,cancelled?2L:1L,1L,signed,"3000000.00",
                cancelled?"CANCELLED":"PENDING_REVIEW",cancelled?"CANCELLED":"NONE",cancelled?UUID.nameUUIDFromBytes(deal.getBytes()).toString():null,
                cancelled?at:null,null,null,false,List.of(s),true,true,true,null);
        return SalesReportFacts.complete(month,source,"c".repeat(64),List.of(f),at,List.of()).registered(projection);
    }
    private Snapshot generate(Fixture f,Key k,SalesReportFacts.Reply facts,boolean bind){
        return f.repository.lock(k,()->{
            var values=SalesReportCalculator.calculate(month,"PERSONAL",k.ref(),11L,21L,facts.facts(),facts.unknownReasons());
            var snapshot=f.repository.publish(k,"11",SalesReportCalculator.periodWatermark(facts,values),Instant.ofEpochMilli(facts.observedAtMs()),values);
            if(bind)f.repository.bindProjection(k,projection,source,11L,21L,Instant.now().toEpochMilli());
            return snapshot;
        });
    }
    private void due(Fixture f){f.jdbc.update("UPDATE business_sales_report_refresh SET next_refresh_ms=0");}
    interface Read{SalesReportAccess.RegisteredRead run(String ref,String scope,String month);}
    private SalesReportAccess access(Read read){
        return new SalesReportAccess(){
            public SalesReportScopeReceipt authorize(String m,SalesReportScopeReceipt.Scope type){throw new AssertionError("后台不能调用用户权限");}
            public SalesReportFacts.Reply read(SalesReportScopeReceipt ignored){throw new AssertionError("后台不能构造用户短票");}
            public RegisteredRead readRegistered(String ref,String key,String m){
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(ref).isEqualTo(projection);assertThat(key).isEqualTo(source);assertThat(m).isEqualTo(month);
                return read.run(ref,key,m);
            }
        };
    }
    @Test
    void onlyRegisteredOriginalMonthRefreshesAndSameSourceNoVersion()throws Exception{
        var f=fixture();var one=generate(f,key,facts(false),true);
        var absent=new Key("d".repeat(64),month,"PERSONAL",1,102,null,null);
        generate(f,absent,facts(false),false);
        var changed=facts(true);var calls=new AtomicInteger();var expired=new AtomicBoolean();
        var worker=new SalesReportRefreshWorker(access((r,s,m)->{
            calls.incrementAndGet();return new SalesReportAccess.RegisteredRead(changed,Instant.now().plusSeconds(expired.get()?-1:120).getEpochSecond());
        }),f.repository);
        due(f);worker.refreshDue();
        var two=f.repository.latest(key).snapshot();
        assertThat(two.version()).isEqualTo(2);assertThat(two.metrics().signedCount()).isZero();
        assertThat(two.previousReportRef()).isEqualTo(one.reportId());assertThat(f.repository.version(key,1)).isEqualTo(one);
        assertThat(f.repository.headVersion(absent)).isEqualTo(1);
        due(f);worker.refreshDue();assertThat(f.repository.headVersion(key)).isEqualTo(2);
        expired.set(true);due(f);worker.refreshDue();assertThat(f.repository.headVersion(key)).isEqualTo(2);
        assertThat(f.jdbc.queryForObject("SELECT last_check_state FROM business_sales_report_refresh",String.class)).isEqualTo("SOURCE_UNAVAILABLE");
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void delayedWorkerCannotOverwriteNewAuthorizedClassificationOrLease()throws Exception{
        var f=fixture();generate(f,key,facts(false),true);due(f);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var worker=new SalesReportRefreshWorker(access((r,s,m)->{
            entered.countDown();
            try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("等待超时");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
            return new SalesReportAccess.RegisteredRead(facts(true),Instant.now().plusSeconds(120).getEpochSecond());
        }),f.repository);
        var pool=Executors.newSingleThreadExecutor();
        try{
            var work=pool.submit(worker::refreshDue);assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            assertThat(f.repository.claimDue(Instant.now().toEpochMilli(),4)).isEmpty(); // 另实例不能重复占本单。
            String anotherProjection=UUID.randomUUID().toString();
            var newer=f.repository.lock(key,()->{
                var snapshot=f.repository.publish(key,"12","f".repeat(64),Instant.now(),
                        new Calculated(new Metrics(2L,"6000000.00",0L,"0.00"),null,null,List.of(),List.of()));
                f.repository.bindProjection(key,anotherProjection,"e".repeat(64),12L,22L,Instant.now().toEpochMilli());
                return snapshot;
            });
            release.countDown();work.get(10,TimeUnit.SECONDS);
            assertThat(f.repository.latest(key).snapshot()).isEqualTo(newer);
            assertThat(f.jdbc.queryForObject("SELECT projection_ref FROM business_sales_report_refresh",String.class)).isEqualTo(anotherProjection);
        }finally{release.countDown();pool.shutdownNow();}
    }
}
