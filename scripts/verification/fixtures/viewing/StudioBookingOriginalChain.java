package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.viewing.*;
import static com.bkanent.common.viewing.StudioBookingTarget.*;
import com.bkanent.customer.config.*;
import com.bkanent.customer.rpc.*;
import com.bkanent.listing.config.*;
import com.bkanent.listing.service.*;
import com.bkanent.listing.rpc.StudioViewingAppointmentRead;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

/** 两个独立 H2 业务库使用原预约业务方法；不把合成签发器冒称真实 Auth 或目标网关。 */
public final class StudioBookingOriginalChain extends ListingDelistH2Fixture implements AutoCloseable{
    public void verifyBrowserCounts(){
        check(value("SELECT COUNT(*) FROM listing_viewing_appointment")==1);
        check(value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment")==1);
        check(value("SELECT COUNT(*) FROM listing_command_receipt WHERE operation='studio.viewing.booking'")==2);
    }
    private static final String KID="v3-booking-unit",AUTH="v3-booking-authority",POL="a".repeat(64);
    private final String secret=id()+id(), customerSecret=id()+id(),tmp=id();
    private final String actor="123";private final long nBroker=41;
    ListingViewingAppointmentService originalFormal;ListingTemporaryAppointmentService originalTemporary;
    private StudioBookingProvider writer;private StudioViewingAppointmentRead reader;private ListingAppointmentLifecycleService lifecycle;
    JdbcTemplate people;private KeyPair kp;private byte[] wire;
    public static StudioBookingOriginalChain open(Path root,Map<String,String> authority)throws Exception{
        var f=new StudioBookingOriginalChain();f.setUp(root);f.init(root,authority);return f;
    }
    public String originalId(boolean formal){return jdbc.queryForObject("SELECT appointment_id FROM "+(formal?"listing_viewing_appointment":"listing_temporary_viewing_appointment"),String.class);}
    public StudioBookingProvider writer(){return writer;}public StudioViewingAppointmentRead reader(){return reader;}
    public ListingAppointmentLifecycleService lifecycle(){return lifecycle;}public String temporaryRef(){return tmp;}public String transportKey(){return secret;}
    public String keyId(){return KID;}public void close(){super.close();}
    private static String id(){return UUID.randomUUID().toString();}private static byte[] utf(String x){return x.getBytes(StandardCharsets.UTF_8);}
    private void init(Path root,Map<String,String> auth)throws Exception{
        wire=utf(secret);
        // 买方搜索原资格查询还会排除未合法复挂牌的历史交易，空表也必须存在。
        jdbc.execute("CREATE TABLE listing_application(application_id CHAR(36) PRIMARY KEY,listing_id BIGINT,type VARCHAR(16),status VARCHAR(24),delist_record_id BIGINT,submitted_version BIGINT)");
        jdbc.execute("CREATE TABLE listing_application_review(review_id CHAR(36) PRIMARY KEY,application_id CHAR(36),listing_id BIGINT,reviewed_submitted_version BIGINT,resulting_version BIGINT,decision VARCHAR(16),application_status VARCHAR(24),listing_status VARCHAR(32),status_record_id BIGINT,reviewer_user_id BIGINT,decided_at TIMESTAMP(6))");
        for(String suffix:List.of("09_primary_signing","09_signing_cancellation","09_signing_revision","09_viewing_appointment","09_temporary_appointment","09_appointment_cancellation","09_signing_approval","09_transfer_submission","09_transfer_completion","10_transfer_return","10_transfer_termination","10_signing_collaboration","10_signing_collaboration_registration","14_signing_appointment_disposition","15_viewing_appointment_day_store_origin","16_completed_transfer_void","28_transfer_private_material_and_void_effect")){
            String f="202612"+suffix.substring(0,2)+"_listing_"+suffix.substring(3)+".sql";
            String ddl=Files.readString(root.resolve("sql/migrations").resolve(f)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
            new ResourceDatabasePopulator(new ByteArrayResource(utf(ddl))).execute(jdbc.getDataSource());
        }
        var cds=new DriverManagerDataSource("jdbc:h2:mem:booking-"+id()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");people=new JdbcTemplate(cds);
        people.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,profile_type VARCHAR(30),deleted INT)");
        people.execute("CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,listing_id BIGINT,customer_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,deleted INT,validation_state VARCHAR(30),status VARCHAR(30),checked_at TIMESTAMP,checked_listing_version VARCHAR(20))");
        people.execute("CREATE TABLE customer_temporary_buyer_owner(buyer_ref VARCHAR(36) PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,verified_ms BIGINT)");
        people.update("INSERT INTO customer_profile VALUES(55,123,41,'CUSTOMER',0)");
        people.update("INSERT INTO customer_listing_inquiry VALUES(39,11,55,123,41,0,'CONFIRMED','OPEN',CURRENT_TIMESTAMP,'5')");
        people.update("INSERT INTO customer_temporary_buyer_owner VALUES(?,123,41,1)",tmp);
        var ap=new CustomerAuthorizationProperties();ap.setEnabled(true);ap.setAuthorityPublicKeys(auth);
        var cp=new CustomerProfileVerifyProperties();var cc=new CustomerProfileVerifyProperties.TrustedCaller();cc.setCallerService(LISTING);cc.setSecret(customerSecret);
        cp.setTrustedCallers(Map.of("booking-customer",cc));
        var rpcIdentity=new CustomerRpcIdentity(cp,ap);
        var originalFormalSource=new ListingViewingAppointmentRpcServiceImpl(rpcIdentity,people);
        var originalTemporarySource=new ListingTemporaryAppointmentRpcServiceImpl(rpcIdentity,people);
        var customers=new StudioBookingCustomerProvider(true,ap,cp,originalFormalSource,originalTemporarySource);
        var lp=new ListingAuthorizationProperties();lp.setEnabled(true);lp.setAuthorityPublicKeys(auth);
        var rp=new ListingRagProperties();var lc=new ListingRagProperties.TrustedCaller();lc.setCallerService(AGENT);lc.setSecret(secret);rp.setTrustedCallers(Map.of(KID,lc));
        var tm=new DataSourceTransactionManager(jdbc.getDataSource());
        var fc=new com.bkanent.listing.customer.ListingViewingAppointmentClient("booking-customer",customerSecret);
        var tc=new com.bkanent.listing.customer.ListingTemporaryAppointmentClient("booking-customer",customerSecret);
        ReflectionTestUtils.setField(fc,"customers",originalFormalSource);ReflectionTestUtils.setField(tc,"customers",originalTemporarySource);
        originalFormal=new ListingViewingAppointmentService(jdbc,tm,fc);originalTemporary=new ListingTemporaryAppointmentService(jdbc,tm,tc);
        jdbc.update("UPDATE listing_info SET community_name=? WHERE id=11","预约合成小区");
        writer=new StudioBookingProvider(true,rp,lp,originalFormal,originalTemporary,receipts,"booking-customer",customerSecret);
        ReflectionTestUtils.setField(writer,"customers",customers);
        lifecycle=new ListingAppointmentLifecycleService(jdbc,tm);reader=new StudioViewingAppointmentRead(lifecycle,rp,lp);
    }
    private static String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));}
    private record Bound(Command c,Delegation d){}
    private final Map<String,Long> ids=Map.of("BROKER",41L,"COMPANY",100L,"ORG_STORE",900L,"STORE",1900L);
    private Bound issue(StudioBookingTarget t,String w,String r,String ss,boolean allowRead){
        long n=Instant.now().getEpochSecond();var ops=new TreeSet<>(t.action().permissions());ops.addAll(List.of("listing.read","customer.read"));if(allowRead)ops.add("listing.viewing.appointment.read.own");
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,1,false,List.copyOf(ops),null,ids,AuthzContract.ALGORITHM,AUTH,null),kp.getPrivate());
        var origin=seal(snapshot,List.copyOf(ops),id(),null,null,POL,nonce(),n);var c=new Command(id(),w,r,ss,t.action(),t.id(),t.listingVersion(),t.payloadHash(),AuthzCanonicalHash.signedResponseHash(origin));
        var b=new ExecutionBinding(AGENT,actor,r,ss,t.action().permissions(),POL,c.digest(),POL,id(),nonce(),n,n+30,AuthzContract.ALGORITHM);
        var curr=seal(snapshot,b.operations(),b.requestId(),r,ss,AuthzCanonicalHash.executionBindingRequestHash(origin,b),b.nonce(),n);
        var ds=t.formal()?new DayStore(ListingRegistrationDayStoreReceipt.businessDate(Instant.ofEpochSecond(n)).toString(),
                new ListingRegistrationDayStoreReceipt.Store(8,899,1899,1),new ListingRegistrationDayStoreReceipt.Store(9,900,1900,1)):null;
        var g=StudioScopedAction.issue(c,origin,b,curr,Instant.ofEpochSecond(n),n+30,AUTH,kp.getPrivate(),ds,"b".repeat(64));
        return new Bound(c,new Delegation(origin,b,curr,g.issuerProof()));
    }
    private AuthzResponse seal(AuthorizationSnapshot snap,List<String> ops,String req,String r,String s,String hash,String nonce,long n){
        String ph=AuthzCanonicalHash.snapshotHash(snap);
        var ctx=AuthzSignature.sign(new AuthorizationContext(actor,1,1,ph,ops,AGENT,req,r,s,POL,hash,nonce,n,n+30,n+60,ids,AuthzContract.ALGORITHM,AUTH,null),kp.getPrivate());
        return new AuthzResponse(snap,ctx,AuthzSignature.sign(new AuthzFreshness(actor,1,1,AuthorizationStatus.ACTIVE,ph,n,n+30,nonce,AuthzContract.ALGORITHM,AUTH,null),kp.getPrivate()));
    }
    private StudioBookingRpc.Result send(Bound b){var c=b.c;var req=sign(KID,wire,LISTING,AGENT,RagOperation.SUBMIT,c.requestId(),c.digest(),actor,b.d.deadline());
        return writer.book(c,req,b.d);}
    private static void fail(Runnable r){try{r.run();throw new AssertionError("异常或撤权目标不可受理");}catch(RuntimeException expect){}}
    private static void check(boolean ok){if(!ok)throw new AssertionError("原预约事实不一致");}
    private void run(){
        long plan=Instant.now().plusSeconds(86400).toEpochMilli();
        for(var k:StudioViewingAppointment.Source.values()){
            var t=new StudioBookingTarget(k,11,5,k==StudioViewingAppointment.Source.FORMAL?"39":tmp,plan);
            var b=issue(t,id(),id(),id(),true);var first=send(b);check(first.appointmentId().equals(send(b).appointmentId()));
            var ref=StudioViewingAppointment.Ref.parse(t.receiptId(first.appointmentId()));var q=new StudioViewingAppointment.Request(id(),ref,5L,null,b.c.authHash());
            var current=reader.read(q,sign(KID,wire,LISTING,AGENT,RagOperation.READ,q.requestId(),q.digest(),actor,b.d.deadline()),b.d.ingress());
            check(current.fact().ref().equals(ref)&&"SCHEDULED".equals(current.fact().status())&&current.fact().plannedAtMs()==plan);
            var v=StudioBookingTarget.parse(t.id(),4L);fail(()->send(issue(v,id(),id(),id(),true)));fail(()->send(issue(t,id(),id(),id(),false)));
            fail(()->send(new Bound(issue(v,id(),id(),id(),true).c,b.d)));
            if(t.formal()){people.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=39");fail(()->send(issue(t,id(),id(),id(),true)));people.update("UPDATE customer_listing_inquiry SET status='OPEN' WHERE id=39");}
            else{people.update("UPDATE customer_temporary_buyer_owner SET broker_id=42");fail(()->send(issue(t,id(),id(),id(),true)));people.update("UPDATE customer_temporary_buyer_owner SET broker_id=41");}
        }
        check(value("SELECT COUNT(*) FROM listing_viewing_appointment WHERE listing_id=11 AND actor_user_id=123 AND broker_id=41")==1);
        check(value("SELECT COUNT(*) FROM listing_temporary_viewing_appointment WHERE listing_id=11 AND actor_user_id=123 AND broker_id=41")==1);
        check(value("SELECT COUNT(*) FROM listing_viewing_appointment_day_store_origin WHERE attributed_store_org_id=899 AND current_store_org_id=900")==1);
        check(value("SELECT COUNT(*) FROM listing_command_receipt WHERE operation='studio.viewing.booking'")==2);
    }
    public static void main(String[] args)throws Exception{
        var kp=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        try(var f=open(Path.of(args.length==0?"..":args[0]),Map.of(AUTH,ServiceIdentityCrypto.encodePublicKey(kp.getPublic())))){
            f.kp=kp;f.run();StudioBookingWorkbenchFixture.verifyReadOnly(f,kp,AUTH);System.out.println("STUDIO_V3_BOOKING_FORMAL_TEMPORARY_ORIGINALS_H2_READBACK_DENIALS_OK");}
    }
}
