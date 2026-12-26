package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** 业务本人鉴权之外只挡处于本案生效窗的本项数据，不增加任何权限。 */
public final class CustomerHrCaseBusinessFence {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(CustomerHrCaseBusinessFence.class);
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc marketing;
    private final Pin pin;
    private final String id;
    private final PrivateKey key;
    private final Clock clock;
    private final boolean coldVisibilityDiagnostic;
    private CustomerHrCaseAdmission admission;
    private CustomerHrPartialPreparation partial;
    void bindPartial(CustomerHrPartialPreparation value){if(partial!=null)throw denied();partial=java.util.Objects.requireNonNull(value);}
    void bindAdmission(CustomerHrCaseAdmission source){this.admission=source;}
    CustomerHrCaseAdmission nativeAdmission(){return admission;}
    public void lockNativeAdmission(){if(admission!=null)admission.lockSignedActor();}
    public void checkProfileAdmission(){if(admission!=null)admission.allowProfile();}
    public void checkInquiryAdmission(long profile){if(admission!=null)admission.allowInquiry(profile);}
    CustomerHrCaseBusinessFence(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc marketing,Pin pin,String id,PrivateKey key,Clock clock) {
        this(jdbc,marketing,pin,id,key,clock,false);
    }
    CustomerHrCaseBusinessFence(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc marketing,Pin pin,String id,PrivateKey key,
            Clock clock,boolean coldVisibilityDiagnostic) {
        this.jdbc=jdbc; this.marketing=marketing; this.pin=pin; this.id=id; this.key=key; this.clock=clock;
        this.coldVisibilityDiagnostic=coldVisibilityDiagnostic;
    }
    public boolean profile(long resource,Long owner,Long broker) { return check("PROFILE",resource,owner,broker,false); }
    public boolean inquiry(long resource,Long owner,Long broker) { return check("INQUIRY",resource,owner,broker,false); }
    public boolean visibleProfile(long resource,Long owner,Long broker) { return visibleInList("PROFILE",resource,owner,broker); }
    public boolean visibleInquiry(long resource,Long owner,Long broker) { return visibleInList("INQUIRY",resource,owner,broker); }
    public void requireProfileWrite(long resource,Long owner,Long broker) { write("PROFILE",resource,owner,broker); }
    public void requireInquiryWrite(long resource,Long owner,Long broker) { write("INQUIRY",resource,owner,broker); }
    private boolean visibleInList(String kind,long resource,Long owner,Long broker) {
        try { check(kind,resource,owner,broker,true); return true; }
        catch (PendingResource fenced) { return false; }
    }
    private void write(String kind,long resource,Long owner,Long broker) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw denied();
        releaseReservationIfSafe(kind,resource);
        check(kind,resource,owner,broker,false);
    }
    void releaseReservationIfSafe(String kind,long resource) {
        releaseReservationIfSafe(kind,resource,new java.util.HashMap<>());
    }
    void releaseReservationIfSafe(String kind,long resource,Map<String,ReleaseProof> verified) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw denied();
        if(partial!=null)partial.allowResources(kind,List.of(resource));
        var holds=jdbc.query("""
                SELECT h.case_ref,h.version_no,p.target_digest,p.receipt_id FROM customer_hr_case_reservation h
                JOIN customer_hr_case_prepared p ON p.case_ref=h.case_ref AND p.version_no=h.version_no
                WHERE h.resource_kind=? AND h.resource_id=? FOR UPDATE
                """,(r,n)->new Row(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),0,0),kind,resource);
        if (holds.isEmpty()) return;
        if (holds.size()!=1) throw denied();
        releaseExact(kind,resource,holds.get(0),verified);
    }
    record ReleaseProof(HrHandoffEffectiveVisibilityRpc.Query query,HrHandoffEffectiveVisibilityRpc.Proof proof){}
    void releaseReservationPageIfSafe(String kind,List<Long> resources,Map<String,ReleaseProof> verified){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||resources.isEmpty()||resources.size()>com.bkanent.common.authz.HrHandoffJdbcPages.PAGE_SIZE
                ||(!"PROFILE".equals(kind)&&!"INQUIRY".equals(kind))
                ||resources.stream().anyMatch(i->i==null||i<=0)
                ||!resources.equals(resources.stream().distinct().sorted().toList()))throw denied();
        if(partial!=null)partial.allowResources(kind,resources);
        // 原档、原咨询已先按相同实ID顺序锁定；只查当前这页预约锁，保留原旧案中央释放凭证。
        String markers=String.join(",",java.util.Collections.nCopies(resources.size(),"?"));
        var args=new java.util.ArrayList<Object>();args.add(kind);args.addAll(resources);
        record Held(long resource,Row row){}
        var holds=jdbc.query("""
                SELECT h.resource_id,h.case_ref,h.version_no,p.target_digest,p.receipt_id FROM customer_hr_case_reservation h
                JOIN customer_hr_case_prepared p ON p.case_ref=h.case_ref AND p.version_no=h.version_no
                WHERE h.resource_kind=? AND h.resource_id IN (
                """+markers+") ORDER BY h.resource_id FOR UPDATE",(r,n)->new Held(r.getLong(1),
                    new Row(UUID.fromString(r.getString(2)),r.getLong(3),r.getString(4),r.getString(5),0,0)),args.toArray());
        var byId=new java.util.HashMap<Long,Row>();
        for(var h:holds){
            if(!resources.contains(h.resource())||byId.putIfAbsent(h.resource(),h.row())!=null)throw denied();
        }
        for(long resource:resources){
            var held=byId.get(resource);if(held==null)continue;
            releaseExact(kind,resource,held,verified);
        }
    }
    private void releaseExact(String kind,long resource,Row held,Map<String,ReleaseProof> verified){
        String binding=held.ref()+"\n"+held.version()+"\n"+held.target()+"\n"+held.receipt();
        var prior=verified.get(binding);
        if(prior==null){
            var q=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,Domain.CUSTOMER,
                    held.ref(),held.version(),held.target(),held.receipt(),clock.instant(),id,key);
            var signed=marketing.check(q);if(signed==null)throw denied();
            signed.verify(q,pin,clock.instant());
            prior=new ReleaseProof(q,signed);verified.put(binding,prior);
        }else{
            // 仅当前事务同一原案的确切释放凭证可复用，每项仍核原签名、期限和精确预约行。
            prior.proof().verify(prior.query(),pin,clock.instant());
        }
        if(jdbc.update("DELETE FROM customer_hr_case_reservation WHERE resource_kind=? AND resource_id=? AND case_ref=? AND version_no=?",
                kind,resource,held.ref().toString(),held.version())!=1)throw denied();
    }
    private String actualHistory(){
        String old="""
                SELECT f.resource_kind,f.resource_id,e.case_ref,e.version_no,e.target_digest,e.receipt_id,
                       f.original_owner,f.original_broker,f.next_owner,f.next_broker,e.applied_seq
                FROM customer_hr_case_fence f JOIN customer_hr_case_effect e ON e.case_ref=f.case_ref AND e.version_no=f.version_no
                """;
        if(partial==null)return old;
        return old+"""
                UNION ALL
                SELECT f.resource_kind,f.resource_id,e.case_ref,e.version_no,e.target_digest,e.receipt_id,
                       f.original_owner,f.original_broker,f.next_owner,f.next_broker,e.applied_seq
                FROM customer_hr_committed_resource f JOIN customer_hr_case_effect e ON e.case_ref=f.case_ref AND e.version_no=f.version_no
                """;
    }
    private void requireNoLocalPartialEffect(String kind,List<Long> resources,boolean inList){
        if(partial==null)return;
        var args=new java.util.ArrayList<Object>();args.add(kind);args.addAll(resources);
        String placeholders=String.join(",",java.util.Collections.nCopies(resources.size(),"?"));
        boolean pending=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM customer_hr_committed_resource r"
                +" LEFT JOIN customer_hr_case_effect e ON e.case_ref=r.case_ref AND e.version_no=r.version_no"
                +" WHERE r.resource_kind=? AND r.resource_id IN ("+placeholders+") AND e.case_ref IS NULL)",Boolean.class,args.toArray()));
        if(pending){if(inList)throw new PendingResource();throw denied();}
    }
    List<CustomerHrCompletedLineage.Hop> completedResponsibility(String kind,long resource,Map<String,Boolean> verified) {
        if (resource<=0 || (!"PROFILE".equals(kind) && !"INQUIRY".equals(kind) && !"PROJECT".equals(kind))) throw denied();
        requireNoLocalPartialEffect(kind,List.of(resource),false);
        var hops=jdbc.query("""
                SELECT case_ref,version_no,target_digest,receipt_id,original_owner,original_broker,next_owner,next_broker
                FROM (
                """+actualHistory()+") h WHERE resource_kind=? AND resource_id=? ORDER BY applied_seq LIMIT 17",(r,n)->new CustomerHrCompletedLineage.Hop(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),
                        new CustomerHrCompletedLineage.Party(r.getLong(5),r.getLong(6)),
                        new CustomerHrCompletedLineage.Party(r.getLong(7),r.getLong(8))),kind,resource);
        verifyCompletedHops(hops,verified);
        return List.copyOf(hops);
    }
    Map<Long,List<CustomerHrCompletedLineage.Hop>> completedResponsibilityBatch(String kind,List<Long> resources,Map<String,Boolean> verified){
        if(resources.isEmpty()||resources.size()>com.bkanent.common.authz.HrHandoffJdbcPages.PAGE_SIZE
                ||resources.stream().anyMatch(n->n==null||n<=0)||java.util.Set.copyOf(resources).size()!=resources.size()
                ||(!"PROFILE".equals(kind)&&!"INQUIRY".equals(kind)&&!"PROJECT".equals(kind)))throw denied();
        String markers=String.join(",",java.util.Collections.nCopies(resources.size(),"?"));
        var args=new java.util.ArrayList<Object>();args.add(kind);args.addAll(resources);
        record ResourceHop(long resource,CustomerHrCompletedLineage.Hop hop){}
        // 每个原项的历史边仍限定到第17项以拒绝超限，既不漏原完成案也不扩大范围。
        requireNoLocalPartialEffect(kind,resources,false);
        var rows=jdbc.query("""
                SELECT resource_id,case_ref,version_no,target_digest,receipt_id,original_owner,original_broker,next_owner,next_broker
                FROM (
                    SELECT f.resource_id,f.case_ref,f.version_no,f.target_digest,f.receipt_id,
                        f.original_owner,f.original_broker,f.next_owner,f.next_broker,
                        ROW_NUMBER() OVER (PARTITION BY f.resource_id ORDER BY f.applied_seq) AS item_hop
                    FROM (
                """+actualHistory()+") f WHERE f.resource_kind=? AND f.resource_id IN ("+markers+")) h WHERE item_hop<=17 ORDER BY resource_id,item_hop",
                (r,n)->new ResourceHop(r.getLong(1),new CustomerHrCompletedLineage.Hop(UUID.fromString(r.getString(2)),
                    r.getLong(3),r.getString(4),r.getString(5),new CustomerHrCompletedLineage.Party(r.getLong(6),r.getLong(7)),
                    new CustomerHrCompletedLineage.Party(r.getLong(8),r.getLong(9)))),args.toArray());
        var grouped=new java.util.LinkedHashMap<Long,List<CustomerHrCompletedLineage.Hop>>();
        for(long resource:resources)grouped.put(resource,new java.util.ArrayList<>());
        for(var row:rows){
            var hops=grouped.get(row.resource());if(hops==null)throw denied();hops.add(row.hop());
        }
        for(var pair:grouped.entrySet()){
            verifyCompletedHops(pair.getValue(),verified);
            pair.setValue(List.copyOf(pair.getValue()));
        }
        return Map.copyOf(grouped);
    }
    Runnable completedEffectProof(Target t,String receipt){
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,t.source().caseRef(),t.version(),t.binding(),receipt,clock.instant(),id,key);
        var result=checkedVisibilityRpc(q);if(result==null)throw denied();
        result.verify(q,pin,clock.instant());return ()->result.verify(q,pin,clock.instant());
    }
    private void verifyCompletedHops(List<CustomerHrCompletedLineage.Hop> hops,Map<String,Boolean> verified){
        if(hops.size()>16)throw denied();
        for(var hop:hops) {
            // 只有中央确认四域全部生效才接受旧案责任；本域本地写入不能单独成为完成证。
            String bound=hop.ref()+"\n"+hop.version()+"\n"+hop.target()+"\n"+hop.receipt();
            if(verified.containsKey(bound))continue;
            var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,hop.ref(),hop.version(),hop.target(),hop.receipt(),clock.instant(),id,key);
            var p=checkedVisibilityRpc(q);
            if(p==null)throw denied();
            p.verify(q,pin,clock.instant());
            verified.put(bound,Boolean.TRUE);
        }
    }
    boolean sameCompletedHolder(String kind,long resource,CustomerHrCompletedLineage.Party origin,CustomerHrCompletedLineage.Party current) {
        if(!origin.valid()||!current.valid())return false;
        return CustomerHrCompletedLineage.matches(completedResponsibility(kind,resource,new java.util.HashMap<>()),origin,current);
    }
    private static final class PendingResource extends RuntimeException { }
    private record Row(UUID ref,long version,String target,String receipt,long owner,long broker) { }
    private boolean check(String kind,long resource,Long observedOwner,Long observedBroker,boolean inList) {
        if (resource<=0) throw denied();
        try {
            requireNoLocalPartialEffect(kind,List.of(resource),inList);
            final var rows=jdbc.query("""
                    SELECT case_ref,version_no,target_digest,receipt_id,next_owner,next_broker FROM (
                    """+actualHistory()+") h WHERE resource_kind=? AND resource_id=? ORDER BY applied_seq DESC LIMIT 17",(r,n)->new Row(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6)),kind,resource);
            if (rows.isEmpty()) return false;
            try {
                if (rows.size()>16 || observedOwner==null || observedBroker==null || observedOwner!=rows.get(0).owner() || observedBroker!=rows.get(0).broker()) throw denied();
                for (var row:rows) {
                var req=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,row.ref(),row.version(),row.target(),row.receipt(),clock.instant(),id,key);
                var proof=checkedVisibilityRpc(req);
                if (proof==null) throw denied();
                    proof.verify(req,pin,clock.instant());
                }
                return true;
            } catch (RuntimeException pending) {
                if (inList) throw new PendingResource();
                throw pending;
            }
        } catch (PendingResource|AuthzException invalid) { throw invalid; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }
    private HrHandoffEffectiveVisibilityRpc.Proof checkedVisibilityRpc(HrHandoffEffectiveVisibilityRpc.Query request) {
        try {
            return marketing.check(request);
        } catch (RuntimeException failed) {
            if(coldVisibilityDiagnostic) {
                // 仅隔离冷验收区分真实传输超时；不输出异常正文、身份、请求或凭据，也不改变拒绝。
                Throwable cause=failed;
                for(int i=0;i<8 && cause!=null;i++,cause=cause.getCause()) {
                    if(cause instanceof org.apache.dubbo.remoting.TimeoutException timeout) {
                        if(timeout.isClientSide())LOG.warn("HR_CUSTOMER_COLD_VISIBILITY_RPC_CHECK_TIMEOUT CLIENT_SEND");
                        else if(timeout.isServerSide())LOG.warn("HR_CUSTOMER_COLD_VISIBILITY_RPC_CHECK_TIMEOUT SERVER_RESPONSE");
                        break;
                    }
                }
            }
            throw failed;
        }
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH},havingValue="true")
class CustomerHrCaseBusinessFenceConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(CustomerHrCaseBusinessFenceConfiguration.class);
    private static final int VISIBILITY_RPC_TIMEOUT_MS=900;
    private static final int TRANSPORT_ECHO_ATTEMPTS=4;
    private static final long TRANSPORT_BUDGET_MS=8_000;
    private static final long TRANSPORT_PAUSE_MS=250;
    @DubboReference(group=HrHandoffEffectiveVisibilityRpc.GROUP,version=HrHandoffEffectiveVisibilityRpc.VERSION,
            retries=0,timeout=VISIBILITY_RPC_TIMEOUT_MS,check=false)
    private HrHandoffEffectiveVisibilityRpc visibility;
    @Bean
    @ConditionalOnProperty(name="handoff.hr-rehearsal.customer-visibility-transport-probe",havingValue="true")
    org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationReadyEvent> customerVisibilityTransport(Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return event->{
            long start=System.nanoTime();
            requireTransportEcho(visibility);
            LOG.info("HR_ISOLATED_CUSTOMER_VISIBILITY_TRANSPORT_READY elapsed_ms={}",(System.nanoTime()-start)/1_000_000);
        };
    }
    static void requireTransportEcho(HrHandoffEffectiveVisibilityRpc sameProxy) {
        requireTransportEcho(sameProxy,System::nanoTime,()->{
            try { Thread.sleep(TRANSPORT_PAUSE_MS); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("隔离交接可见性传输探活已取消");
            }
        });
    }
    static void requireTransportEcho(HrHandoffEffectiveVisibilityRpc sameProxy,java.util.function.LongSupplier nanos,Runnable pause) {
        // 仅隔离启动探活等待同一注入代理；原 RPC 单次超时、业务读和权限判定不变。
        if(!(sameProxy instanceof org.apache.dubbo.rpc.service.EchoService echo))
            throw new IllegalStateException("隔离交接可见性代理缺原生回声能力");
        long start=nanos.getAsLong();
        for(int attempt=1;attempt<=TRANSPORT_ECHO_ATTEMPTS;attempt++) {
            if(Thread.currentThread().isInterrupted())
                throw new IllegalStateException("隔离交接可见性传输探活已取消");
            long elapsed=(nanos.getAsLong()-start)/1_000_000L;
            if(elapsed>=TRANSPORT_BUDGET_MS-VISIBILITY_RPC_TIMEOUT_MS)break;
            // 每次用新随机回声，迟到响应不得作为后续尝试就绪证据。
            String challenge="hr-isolated-visibility-transport:"+UUID.randomUUID();
            Object response;
            try { response=echo.$echo(challenge); }
            catch (RuntimeException failed) {
                elapsed=(nanos.getAsLong()-start)/1_000_000L;
                if(!transportEchoTimedOut(failed)) {
                    LOG.warn("HR_ISOLATED_CUSTOMER_VISIBILITY_TRANSPORT_ECHO attempt={} outcome=UNEXPECTED elapsed_ms={}",attempt,elapsed);
                    throw new IllegalStateException("隔离交接可见性传输探活遇到非超时错误");
                }
                LOG.warn("HR_ISOLATED_CUSTOMER_VISIBILITY_TRANSPORT_ECHO attempt={} outcome=TIMEOUT elapsed_ms={}",attempt,elapsed);
                if(attempt==TRANSPORT_ECHO_ATTEMPTS || elapsed>=TRANSPORT_BUDGET_MS-VISIBILITY_RPC_TIMEOUT_MS-TRANSPORT_PAUSE_MS)break;
                pause.run();
                continue;
            }
            elapsed=(nanos.getAsLong()-start)/1_000_000L;
            if(Thread.currentThread().isInterrupted())
                throw new IllegalStateException("隔离交接可见性传输探活已取消");
            if(!challenge.equals(response)) {
                LOG.warn("HR_ISOLATED_CUSTOMER_VISIBILITY_TRANSPORT_ECHO attempt={} outcome=MISMATCH elapsed_ms={}",attempt,elapsed);
                throw new IllegalStateException("隔离交接可见性传输回声不一致");
            }
            if(elapsed>=TRANSPORT_BUDGET_MS)break;
            LOG.info("HR_ISOLATED_CUSTOMER_VISIBILITY_TRANSPORT_ECHO attempt={} outcome=READY elapsed_ms={}",attempt,elapsed);
            return;
        }
        throw new IllegalStateException("隔离交接可见性传输探活已达到尝试次数或时限");
    }
    private static boolean transportEchoTimedOut(RuntimeException failed) {
        Throwable cause=failed;
        for(int i=0;i<8 && cause!=null;i++,cause=cause.getCause()) {
            if(cause instanceof org.apache.dubbo.rpc.RpcException rpc
                    && rpc.getCode()!=org.apache.dubbo.rpc.RpcException.UNKNOWN_EXCEPTION)return rpc.isTimeout();
            if(cause instanceof org.apache.dubbo.remoting.TimeoutException)return true;
        }
        return false;
    }
    @Bean
    CustomerHrCaseBusinessFence customerHrCaseFence(JdbcTemplate jdbc,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var pin=new Pin(env.getRequiredProperty(P+"marketing.key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"marketing.public-key")));
        var id=env.getRequiredProperty(P+"source-customer.key-id");
        var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"source-customer.private-key-file")));
        var clock=Clock.systemUTC();
        var f=new CustomerHrCaseBusinessFence(jdbc,visibility,pin,id,key,clock,
                env.getProperty("handoff.hr-rehearsal.customer-cold-visibility-diagnostic",Boolean.class,false));
        if(env.getProperty(HrHandoffCustomerDomainRpc.SWITCH,Boolean.class,false))
            f.bindAdmission(new CustomerHrCaseAdmission(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),
                    visibility,pin,id,key,clock));
        return f;
    }
}
