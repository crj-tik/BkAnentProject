package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class CustomerHrResponsibilityCasTest {
    @Test void physicalDualCasCannotBypassPreparedReceiptAndIncompleteCaseDoesNotExposeHandler() throws Exception {
        var db=new EmbeddedDatabaseBuilder().setName("hr-cas-"+UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(db); var keys=KeyPairGenerator.getInstance("Ed25519");
            var marketing=keys.generateKeyPair(); var auth=keys.generateKeyPair(); var customer=keys.generateKeyPair();
            var marketPin=new Pin("case-marketing",marketing.getPublic()); var authPin=new Pin("case-auth",auth.getPublic());
            var customerPin=new Pin("case-customer",customer.getPublic()); var clock=Clock.fixed(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),ZoneOffset.UTC);
            jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,owner_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,identity_revision BIGINT NOT NULL,deleted INT NOT NULL,updated_at TIMESTAMP NOT NULL)");
            jdbc.execute("CREATE TABLE customer_profile_original_store(profile_id BIGINT PRIMARY KEY,company_id BIGINT,store_org_id BIGINT,initial_owner_user_id BIGINT,initial_broker_id BIGINT,initial_identity_revision BIGINT)");
            jdbc.execute("CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,customer_id BIGINT NOT NULL,listing_id BIGINT NOT NULL,owner_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,deleted INT NOT NULL,status VARCHAR(16) NOT NULL,updated_at TIMESTAMP NOT NULL)");
            jdbc.execute("CREATE TABLE customer_inquiry_day_store_origin(inquiry_id BIGINT PRIMARY KEY,company_id BIGINT,listing_id BIGINT,actor_user_id BIGINT,broker_id BIGINT)");
            var sql=Files.readString(Path.of("../scripts/verification/fixtures/customer-hr-case-effective-cas.sql"))
                    .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB", "")
                    .replace(" KEY ix_chr_case_resource(resource_kind,resource_id),","").replace("resource_kind IN ('PROFILE','INQUIRY')","resource_kind IN ('PROFILE','INQUIRY','PROJECT')");
            for (var q:sql.split(";\\s*\\n")) if(!q.isBlank()) jdbc.execute(q);
            jdbc.update("INSERT INTO customer_profile VALUES (901,123,41,3,0,CURRENT_TIMESTAMP),(909,125,45,0,0,CURRENT_TIMESTAMP)");
            jdbc.update("INSERT INTO customer_profile_original_store VALUES(901,50,881,123,41,3)");
            jdbc.update("INSERT INTO customer_listing_inquiry VALUES(902,901,77,123,41,0,'FOLLOWING',CURRENT_TIMESTAMP)");
            jdbc.update("INSERT INTO customer_inquiry_day_store_origin VALUES(902,50,77,123,41)");
            jdbc.execute("CREATE TABLE customer_buyer_project_relationship(first_inquiry_id BIGINT PRIMARY KEY,first_source_profile_id BIGINT,first_company BIGINT,first_store BIGINT)");
            jdbc.execute("CREATE TABLE customer_buyer_project_current(first_inquiry_id BIGINT PRIMARY KEY,current_actor BIGINT,current_broker BIGINT,relation_version BIGINT,updated_ms BIGINT)");
            jdbc.update("INSERT INTO customer_buyer_project_relationship VALUES(902,901,50,881),(903,909,50,881),(904,909,50,881)");
            jdbc.update("INSERT INTO customer_buyer_project_current VALUES(903,123,41,2,1),(904,125,45,2,1)");
            var originalProjects=jdbc.queryForList("SELECT * FROM customer_buyer_project_relationship ORDER BY first_inquiry_id");

            var original1=jdbc.queryForList("SELECT * FROM customer_profile_original_store");
            var original2=jdbc.queryForList("SELECT * FROM customer_inquiry_day_store_origin");
            var c=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,123,124,"1".repeat(64));
            var t=new Target(c,881,1,"2".repeat(64));
            var source="3".repeat(64); long sec=clock.instant().getEpochSecond();
            var accepted="4".repeat(64); var review=authority(auth,t,Action.INDEPENDENT_REVIEW,accepted,sec);
            var decision=HrHandoffCompletionEvidence.digest(review.action().name()+"\n"+t.binding()+"\n"+review.actor()+"\n"+review.request()+"\n"+accepted);
            var activation=authority(auth,t,Action.ACTIVATE,"5".repeat(64),sec);
            var capture=new CustomerHrResponsibilityCas.LocalCut(source,List.of(
                    new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.PROFILE,901,901,41,3,"6".repeat(64)),
                    new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.INQUIRY,902,901,41,3,"7".repeat(64)),
                    new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.PROJECT,902,901,41,1,"8".repeat(64)),
                    new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.PROJECT,903,909,41,2,"9".repeat(64))));
            // 单元验真实数据库 CAS，范围和全域签发器并未装到实际业务层。
            var writer=new CustomerHrResponsibilityCas(jdbc,50,marketPin,authPin,(exact,expected)->{ assertEquals(t,exact); return capture; },clock);
            var closed=new java.util.concurrent.atomic.AtomicBoolean(false);
            HrHandoffEffectiveVisibilityRpc status=q->{ q.verify(customerPin,clock.instant());
                if (!closed.get()) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),marketPin.id(),marketing.getPrivate()); };
            var fence=new CustomerHrCaseBusinessFence(jdbc,status,marketPin,customerPin.id(),customer.getPrivate(),clock);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(db));
            assertThrows(AuthzException.class,()->writer.apply(commit(marketing,t,decision,source,"0".repeat(64),activation,sec)));
            var prep=new CustomerHrResponsibilityCas.PrepareOrder(t,decision,source,review,UUID.randomUUID(),sec,sec+7,marketPin.id(),null);
            var prepared=writer.prepare(new CustomerHrResponsibilityCas.PrepareOrder(t,decision,source,review,prep.nonce(),sec,sec+7,marketPin.id(),
                    sign("bkanent:marketing-to-customer:hr-case-prepare-cas:v1",prep.bytes(),marketing.getPrivate())));
            assertEquals(123L,owner(jdbc,"customer_profile",901));
            assertTrue(fence.visibleProfile(901,123L,41L));
            assertThrows(AuthzException.class,()->tx.executeWithoutResult(x->fence.requireProfileWrite(901,123L,41L)));
            tx.executeWithoutResult(x->fence.requireProfileWrite(909,125L,45L));
            var apply=commit(marketing,t,decision,source,prepared,activation,sec);
            jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=902");
            assertThrows(AuthzException.class,()->writer.apply(apply));
            assertEquals(123L,owner(jdbc,"customer_profile",901));
            assertEquals(123L,jdbc.queryForObject("SELECT current_actor FROM customer_buyer_project_current WHERE first_inquiry_id=903",Long.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_current WHERE first_inquiry_id=902",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_hr_case_effect",Integer.class));
            jdbc.update("UPDATE customer_listing_inquiry SET status='FOLLOWING' WHERE id=902");
            var effective=writer.apply(apply); assertEquals(effective,writer.apply(apply));
            assertEquals(124L,owner(jdbc,"customer_profile",901)); assertEquals(124L,owner(jdbc,"customer_listing_inquiry",902));
            assertEquals(42L,jdbc.queryForObject("SELECT broker_id FROM customer_listing_inquiry WHERE id=902",Long.class));
            assertEquals(original1,jdbc.queryForList("SELECT * FROM customer_profile_original_store"));
            assertEquals(original2,jdbc.queryForList("SELECT * FROM customer_inquiry_day_store_origin"));
            assertEquals(originalProjects,jdbc.queryForList("SELECT * FROM customer_buyer_project_relationship ORDER BY first_inquiry_id"));
            assertEquals(List.of(902L,903L),jdbc.queryForList("SELECT first_inquiry_id FROM customer_buyer_project_current WHERE current_actor=124 ORDER BY first_inquiry_id",Long.class));
            assertEquals(List.of(2L,3L,2L),jdbc.queryForList("SELECT relation_version FROM customer_buyer_project_current ORDER BY first_inquiry_id",Long.class));
            assertEquals(125L,jdbc.queryForObject("SELECT current_actor FROM customer_buyer_project_current WHERE first_inquiry_id=904",Long.class));
            assertThrows(AuthzException.class,()->fence.completedResponsibility("PROJECT",902,new HashMap<>()));

            assertFalse(fence.visibleProfile(901,124L,42L)); assertTrue(fence.visibleProfile(909,125L,45L));
            assertThrows(AuthzException.class,()->fence.inquiry(902,124L,42L));
            closed.set(true);
            assertFalse(fence.visibleProfile(901,123L,41L)); assertTrue(fence.visibleProfile(901,124L,42L));
            tx.executeWithoutResult(x->fence.requireInquiryWrite(902,124L,42L));
            assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM customer_hr_case_reservation",Integer.class));
            assertEquals(1,fence.completedResponsibility("PROJECT",902,new HashMap<>()).size());
            assertEquals(1,fence.completedResponsibility("PROJECT",903,new HashMap<>()).size());
            assertEquals(0,fence.completedResponsibility("PROJECT",904,new HashMap<>()).size());
            var sameCut=new HashMap<String,Boolean>();
            var completedPage=fence.completedResponsibilityBatch("PROJECT",List.of(902L,903L,904L),sameCut);
            assertEquals(fence.completedResponsibility("PROJECT",902,new HashMap<>()),completedPage.get(902L));
            assertEquals(fence.completedResponsibility("PROJECT",903,new HashMap<>()),completedPage.get(903L));
            assertEquals(List.of(),completedPage.get(904L));assertEquals(1,sameCut.size());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_hr_case_effect",Integer.class));
            System.out.println("HR_CUSTOMER_REAL_SQL_DUAL_CAS_ROLLBACK_PREPARE_AND_PARTIAL_VISIBILITY_FIXTURE_OK");
        } finally { db.shutdown(); }
    }
    @Test void coldVisibilityLogsOnlyTypedTransportPhaseAndStillFailsClosed() throws Exception {
        var db=new EmbeddedDatabaseBuilder().setName("hr-cold-diagnostic-"+UUID.randomUUID()+";MODE=MySQL")
                .setType(EmbeddedDatabaseType.H2).build();
        var logger=(ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(CustomerHrCaseBusinessFence.class);
        var events=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();logger.addAppender(events);
        try {
            var jdbc=new JdbcTemplate(db);var keys=KeyPairGenerator.getInstance("Ed25519");
            var market=keys.generateKeyPair(); var customer=keys.generateKeyPair(); var clock=Clock.systemUTC();
            var ref=UUID.randomUUID();
            jdbc.execute("CREATE TABLE customer_hr_case_fence(case_ref VARCHAR(36),version_no BIGINT,resource_kind VARCHAR(16),resource_id BIGINT,original_owner BIGINT,original_broker BIGINT,next_owner BIGINT,next_broker BIGINT)");
            jdbc.execute("CREATE TABLE customer_hr_case_effect(case_ref VARCHAR(36),version_no BIGINT,target_digest VARCHAR(64),receipt_id VARCHAR(64),applied_seq BIGINT)");
            jdbc.update("INSERT INTO customer_hr_case_fence VALUES (?,1,'PROFILE',901,123,41,124,42)",ref.toString());
            jdbc.update("INSERT INTO customer_hr_case_effect VALUES (?,1,?,?,1)",ref.toString(),"1".repeat(64),"2".repeat(64));
            var cause=new java.util.concurrent.atomic.AtomicReference<RuntimeException>();
            HrHandoffEffectiveVisibilityRpc rpc=q->{throw cause.get();};
            var pin=new Pin("case-marketing",market.getPublic());
            var off=new CustomerHrCaseBusinessFence(jdbc,rpc,pin,"case-customer",customer.getPrivate(),clock);
            var on=new CustomerHrCaseBusinessFence(jdbc,rpc,pin,"case-customer",customer.getPrivate(),clock,true);
            var loopback=new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(),1025);
            for(boolean server:new boolean[]{false,true}) {
                cause.set(new org.apache.dubbo.rpc.RpcException("SYNTHETIC_CONTENT_MUST_NOT_BE_LOGGED",
                        new org.apache.dubbo.remoting.TimeoutException(server,loopback,loopback,"SYNTHETIC_CONTENT_MUST_NOT_BE_LOGGED")));
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                            assertThrows(AuthzException.class,()->off.profile(901,124L,42L)).code());
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                            assertThrows(AuthzException.class,()->on.profile(901,124L,42L)).code());
            }
            // 普通异常碰巧写着“timeout”也不是明确的 Dubbo 传输原因。
            cause.set(new IllegalStateException("SYNTHETIC_CONTENT_MUST_NOT_BE_LOGGED timeout"));
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                        assertThrows(AuthzException.class,()->on.profile(901,124L,42L)).code());
            assertEquals(List.of("HR_CUSTOMER_COLD_VISIBILITY_RPC_CHECK_TIMEOUT CLIENT_SEND",
                                 "HR_CUSTOMER_COLD_VISIBILITY_RPC_CHECK_TIMEOUT SERVER_RESPONSE"),
                         events.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList());
            assertTrue(events.list.stream().allMatch(e->e.getThrowableProxy()==null));
        } finally {logger.detachAppender(events);events.stop();db.shutdown();}
    }

    @Test void isolatedVisibilityReadinessUsesOnlyTheSameProxyEchoAndFailsClosed() {
        interface Echoing extends HrHandoffEffectiveVisibilityRpc,org.apache.dubbo.rpc.service.EchoService { }
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var valid=new java.util.concurrent.atomic.AtomicBoolean(true);
        Echoing wire=new Echoing(){
            @Override public Proof check(Query query){throw new AssertionError("回声不得发业务请求");}
            @Override public Object $echo(Object probe){
                calls.incrementAndGet();
                assertTrue(probe instanceof String s && s.startsWith("hr-isolated-visibility-transport:"));
                return valid.get()?probe:"wrong";
            }
        };
        CustomerHrCaseBusinessFenceConfiguration.requireTransportEcho(wire);
        assertEquals(1,calls.get());
        valid.set(false);
        assertThrows(IllegalStateException.class,()->CustomerHrCaseBusinessFenceConfiguration.requireTransportEcho(wire));
        assertEquals(2,calls.get());
        assertThrows(IllegalStateException.class,()->CustomerHrCaseBusinessFenceConfiguration.requireTransportEcho(
                q->{throw new AssertionError("缺回声接口不得降级为业务请求");}));
    }

    @Test void isolatedVisibilityEchoPollsOnlyTypedTimeoutWithinAttemptAndTimeLimits() {
        interface Echoing extends HrHandoffEffectiveVisibilityRpc,org.apache.dubbo.rpc.service.EchoService { }
        var clock=new java.util.concurrent.atomic.AtomicLong();
        var latency=new java.util.concurrent.atomic.AtomicLong(950);
        var pauses=new java.util.concurrent.atomic.AtomicInteger();
        var first=new java.util.concurrent.atomic.AtomicReference<Object>();
        var seen=new ArrayList<Object>();
        var loopback=new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(),1025);
        var actualTimeout=new org.apache.dubbo.rpc.RpcException("synthetic",
                new java.util.concurrent.ExecutionException(new org.apache.dubbo.remoting.TimeoutException(
                        false,loopback,loopback,"synthetic")));
        var failure=new java.util.concurrent.atomic.AtomicReference<RuntimeException>(actualTimeout);
        var outcome=new java.util.concurrent.atomic.AtomicInteger();
        Echoing wire=new Echoing(){
            @Override public Proof check(Query query){throw new AssertionError("探活不发业务 GET/RPC");}
            @Override public Object $echo(Object probe){
                seen.add(probe);
                clock.addAndGet(latency.get()*1_000_000L);
                if(first.compareAndSet(null,probe) || outcome.get()==1)throw failure.get();
                return outcome.get()==2?first.get():probe;
            }
        };
        Runnable pause=()->{pauses.incrementAndGet();clock.addAndGet(250_000_000L);};
        Runnable run=()->CustomerHrCaseBusinessFenceConfiguration.requireTransportEcho(wire,clock::get,pause);
        Runnable reset=()->{first.set(null);seen.clear();clock.set(0);pauses.set(0);};
        run.run();
        assertEquals(2,seen.size());assertEquals(1,pauses.get());assertNotEquals(seen.get(0),seen.get(1));

        reset.run();outcome.set(1);
        assertThrows(IllegalStateException.class,run::run);
        assertEquals(4,seen.size());assertEquals(3,pauses.get());

        reset.run();outcome.set(2);
        assertThrows(IllegalStateException.class,run::run);
        assertEquals(2,seen.size());assertEquals(1,pauses.get());

        reset.run();outcome.set(1);latency.set(8_000);
        assertThrows(IllegalStateException.class,run::run);
        assertEquals(1,seen.size());assertEquals(0,pauses.get());

        reset.run();latency.set(1);
        failure.set(new org.apache.dubbo.rpc.RpcException(org.apache.dubbo.rpc.RpcException.FORBIDDEN_EXCEPTION,actualTimeout));
        assertThrows(IllegalStateException.class,run::run);
        assertEquals(1,seen.size());assertEquals(0,pauses.get());

        reset.run();failure.set(actualTimeout);
        assertThrows(IllegalStateException.class,()->CustomerHrCaseBusinessFenceConfiguration.requireTransportEcho(
                wire,clock::get,()->{throw new IllegalStateException("隔离探活已取消");}));
        assertEquals(1,seen.size());
    }

    private static long owner(JdbcTemplate jdbc,String table,long id) { return jdbc.queryForObject("SELECT owner_user_id FROM "+table+" WHERE id=?",Long.class,id); }
    private static CustomerHrResponsibilityCas.CommitOrder commit(KeyPair k,Target t,String d,String s,String receipt,UserSeal a,long sec) {
        var u=new CustomerHrResponsibilityCas.CommitOrder(t,d,s,receipt,a,UUID.randomUUID(),sec,sec+7,"case-marketing",null);
        return new CustomerHrResponsibilityCas.CommitOrder(t,d,s,receipt,a,u.nonce(),sec,sec+7,u.keyId(),
                sign(CustomerHrResponsibilityCas.PURPOSE,u.bytes(),k.getPrivate()));
    }
    private static UserSeal authority(KeyPair key,Target t,Action a,String prior,long sec) {
        var u=new UserSeal(a,t.binding(),UUID.randomUUID(),107,42,"8".repeat(64),prior,sec,sec+8,"case-auth",null);
        return new UserSeal(a,t.binding(),u.request(),107,42,u.originalRequestDigest(),prior,sec,sec+8,u.keyId(),
                sign("bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),u.bytes(),key.getPrivate()));
    }
    private static String sign(String purpose,byte[] what,PrivateKey key) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,what,key));
    }
}
