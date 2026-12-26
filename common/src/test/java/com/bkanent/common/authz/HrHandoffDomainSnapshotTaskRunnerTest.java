package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static com.bkanent.common.authz.HrHandoffDomainSnapshotTaskRpc.*;
import static org.junit.jupiter.api.Assertions.*;
import java.security.KeyPairGenerator;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class HrHandoffDomainSnapshotTaskRunnerTest {
    @Test void acceptedIsNotCompleteAndSameOriginalCaptureCannotRunTwice() throws Exception{
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:task-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        for(var file:List.of("20261225_hr_local_source_task.sql","20261225_hr_local_source_index.sql")){
            for(var sql:java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations",file)).replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\\s*\\n"))
                if(!sql.isBlank())jdbc.execute(sql);
        }
        var keys=KeyPairGenerator.getInstance("Ed25519");var m=keys.generateKeyPair();var a=keys.generateKeyPair();var d=keys.generateKeyPair();
        var market=new Pin("market",m.getPublic());var auth=new Pin("auth",a.getPublic());var source=new Pin("agent",d.getPublic());
        var domain=Domain.AGENT;var clock=Clock.fixed(Instant.ofEpochSecond(1730000000),ZoneOffset.UTC);
        var target=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),11,100,101,digest("case")),881,1,digest("frozen"));
        var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==domain).map(f->new FamilyCut(f,digest("coverage:"+f.name()),List.of())).toList();
        var peer=ControlledHrDomainSourceFixture.create(target,domain,market,m.getPrivate(),source,d.getPrivate(),auth,a.getPrivate(),clock,cuts);
        var request=Start.sign(peer.request(),peer.reply(),domain,clock.instant(),market.id(),m.getPrivate());
        // 仅H2受控物理槽；真正MySQL连接级互斥和崩溃释放仍需原生验收。
        var held=new AtomicBoolean();HrHandoffDomainSnapshotTaskRunner.Slot controlled=()->{
            if(!held.compareAndSet(false,true))return null;
            return new HrHandoffDomainSnapshotTaskRunner.Lease(){
                @Override public void requireHeld(){assertTrue(held.get());}
                @Override public void close(){assertTrue(held.compareAndSet(true,false));}
            };
        };
        var ready=new CountDownLatch(1);var complete=new CountDownLatch(1);var executions=new AtomicInteger();
        var runner=new HrHandoffDomainSnapshotTaskRunner(jdbc,domain,clock,controlled);
        try{
            var provider=HrHandoffDomainSnapshotTaskProvider.create(domain,runner,peer.backend(),market,source,auth,d.getPrivate(),clock,current->{
                executions.incrementAndGet();ready.countDown();
                try{if(!complete.await(5,TimeUnit.SECONDS))throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
                var index=new HrHandoffLocalSourceIndex(jdbc,domain,source,clock);
                var publication=new HrHandoffLocalSourcePublication(domain,index,source,d.getPrivate(),clock);
                var result=publication.publish(current,()->new HrHandoffLocalSourcePublication.LocalCut(cuts,List.of(),List.of()));
                return new HrHandoffDomainSnapshotTaskRunner.Captured(result.capture(),result.root(),result.pages());
            });
            var query=Query.sign(request.key(),clock.instant(),market.id(),m.getPrivate());
            var absent=provider.status(query);absent.verify(query,source,clock.instant());assertEquals(State.NOT_ACCEPTED,absent.state());
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_source_task",Integer.class));
            var initial=provider.start(request);initial.verify(request,source,clock.instant());
            assertTrue(initial.state()==State.ACCEPTED||initial.state()==State.RUNNING);assertNull(initial.root());
            assertTrue(ready.await(5,TimeUnit.SECONDS));
            var whileRunning=provider.status(query);whileRunning.verify(query,source,clock.instant());
            assertEquals(State.RUNNING,whileRunning.state());assertEquals(0,whileRunning.pages());
            assertEquals(State.RUNNING,provider.start(request).state());assertEquals(1,executions.get());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_source_task",Integer.class));
            complete.countDown();
            View finalView=null;
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(System.nanoTime()<deadline){
                finalView=provider.status(query);finalView.verify(query,source,clock.instant());
                if(finalView.state()==State.CAPTURED)break;
                Thread.sleep(10);
            }
            assertNotNull(finalView);assertEquals(State.CAPTURED,finalView.state());assertEquals(3,finalView.pages());
            assertEquals(sourceDigest(domain,caseKey(target.source(),target.originalStore()),cuts),finalView.root());
            assertEquals(1,executions.get());
            assertEquals(State.CAPTURED,provider.start(request).state());
            assertEquals("SEALED",jdbc.queryForObject("SELECT status FROM hr_local_source_capture WHERE capture_id=?",String.class,request.key().capture().toString()));
        }finally{complete.countDown();runner.close();}
        assertFalse(held.get());
        // 真线程关停中断本次未完成只读工作。新组件只读原中断捕获，不重新执行。
        var second=ControlledHrDomainSourceFixture.create(target,domain,market,m.getPrivate(),source,d.getPrivate(),auth,a.getPrivate(),clock,cuts);
        var secondRequest=Start.sign(second.request(),second.reply(),domain,clock.instant(),market.id(),m.getPrivate());
        var entered=new CountDownLatch(1);var interrupted=new CountDownLatch(1);
        var secondRunner=new HrHandoffDomainSnapshotTaskRunner(jdbc,domain,clock,controlled);
        var secondProvider=HrHandoffDomainSnapshotTaskProvider.create(domain,secondRunner,second.backend(),market,source,auth,d.getPrivate(),clock,current->{
            entered.countDown();
            try{new CountDownLatch(1).await();throw new AssertionError("未完成源不应自然返回");}
            catch(InterruptedException actual){Thread.currentThread().interrupt();interrupted.countDown();throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
        });
        secondProvider.start(secondRequest);assertTrue(entered.await(5,TimeUnit.SECONDS));
        secondRunner.close();assertTrue(interrupted.await(5,TimeUnit.SECONDS));assertFalse(held.get());
        var stoppedQuery=Query.sign(secondRequest.key(),clock.instant(),market.id(),m.getPrivate());
        var restarted=new HrHandoffDomainSnapshotTaskRunner(jdbc,domain,clock,controlled);
        try{
            var after=HrHandoffDomainSnapshotTaskProvider.create(domain,restarted,second.backend(),market,source,auth,d.getPrivate(),clock,current->{
                throw new AssertionError("旧中断capture不能重发");
            });
            var stopped=after.status(stoppedQuery);stopped.verify(stoppedQuery,source,clock.instant());
            assertEquals(State.INTERRUPTED,stopped.state());assertNull(stopped.root());assertEquals(0,stopped.pages());
            assertEquals(State.INTERRUPTED,after.start(secondRequest).state());
        }finally{restarted.close();}
    }
}
