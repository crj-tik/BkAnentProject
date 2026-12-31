package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioSigningPreparation.*;
import static com.bkanent.common.listing.StudioSigningPreparation.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.*;
import com.bkanent.customer.controller.CustomerIdentityAttestationController;
import com.bkanent.customer.rpc.*;
import com.bkanent.customer.service.CustomerIdentityAttestationService;
import com.bkanent.customer.service.impl.StudioCustomerReferenceRehearsal;
import com.bkanent.listing.config.*;
import com.bkanent.listing.controller.*;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.listing.rpc.StudioManagedListingRead;
import com.bkanent.listing.service.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 双域原服务回归，包含实名登记、行版本、原草稿事务和角色可见性。 */
public final class StudioSigningOriginalChain extends ListingRegistrationHttpFixture implements AutoCloseable {
 public StudioSigningAction writer;public StudioSigningDraftOriginalController original; public StudioManagedListingRead reader;
 public StudioCustomerReferenceRehearsal buyers;
 public final String transportKey=UUID.randomUUID().toString(); public final Map<String,Long> ids=Map.of("BROKER",41L,"STORE",8L,"COMPANY",100L,"ORG_STORE",88L);
 private JdbcTemplate customerDb;public MockMvc originalMvc,customerMvc;
 public static StudioSigningOriginalChain open(Path root,Map<String,String> authority)throws Exception{
  var f=new StudioSigningOriginalChain();try{f.initialize(root,authority);return f;}catch(Exception|AssertionError e){f.close();throw e;}}
 @Override public void close(){if(buyers!=null)buyers.close();if(jdbc!=null)super.close();}
 private void initialize(Path root,Map<String,String> trusted)throws Exception{
  setUp(root);createApplications();registrationSetup();insert(11);jdbc.update("UPDATE listing_info SET seller_first_company=100 WHERE id=11");
  for(var file:List.of("20261209_listing_primary_signing.sql","20261215_listing_signing_draft_day_store_origin.sql"))
   new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/"+file))).execute(Objects.requireNonNull(jdbc.getDataSource()));
  var keys=new HashMap<>(trusted);keys.put(KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
  var ca=new CustomerAuthorizationProperties();ca.setEnabled(true);ca.setAuthorityPublicKeys(keys);
  var la=new ListingAuthorizationProperties();la.setEnabled(true);la.setAuthorityPublicKeys(keys);
  var channel=new CustomerProfileVerifyProperties();var lp=new CustomerProfileVerifyProperties.TrustedCaller();lp.setCallerService(LISTING);lp.setSecret(UUID.randomUUID().toString());channel.setTrustedCallers(Map.of("pair",lp));
  var ch=new ListingRagProperties();var ap=new ListingRagProperties.TrustedCaller();ap.setCallerService(AGENT);ap.setSecret(transportKey);ch.setTrustedCallers(Map.of("studio",ap));
  buyers=StudioCustomerReferenceRehearsal.open(keys,"studio",transportKey);customerDb=(JdbcTemplate)ReflectionTestUtils.getField(buyers,"jdbc");
  customerDb.execute("ALTER TABLE customer_profile ADD COLUMN identity_revision BIGINT NOT NULL DEFAULT 0");
  customerDb.update("INSERT INTO customer_profile(id,profile_type,name,owner_user_id,broker_id,deleted,updated_at) VALUES(800,'CUSTOMER','合成买方',123,41,0,CURRENT_TIMESTAMP),(901,'OWNER','合成卖方',123,41,0,CURRENT_TIMESTAMP)");
  customerDb.update("INSERT INTO customer_profile_role VALUES(800,123,41,'CUSTOMER',1),(901,123,41,'OWNER',1)");
  customerDb.update("INSERT INTO customer_person_source VALUES(800,?,'CUSTOMER'),(901,?,'OWNER')",UUID.randomUUID().toString(),UUID.randomUUID().toString());
  customerDb.update("INSERT INTO customer_profile_creation_origin VALUES(800,100),(901,100)");
  var ds=Objects.requireNonNull(customerDb.getDataSource());
  new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/20261209_customer_identity_attestation.sql"))).execute(ds);
  customerDb.execute("CREATE TABLE customer_identity_attestation_history(attestation_id CHAR(36) PRIMARY KEY,profile_id BIGINT,profile_fingerprint BINARY(32),verified_by_user_id BIGINT,verified_at_ms BIGINT,superseded_at_ms BIGINT)");
  byte[] rnd=new byte[32];new SecureRandom().nextBytes(rnd);var proxy=new ProxyFactory(new CustomerIdentityAttestationService(customerDb,Base64.getEncoder().encodeToString(rnd)));
  proxy.setProxyTargetClass(true);proxy.addAdvice(new TransactionInterceptor(new JdbcTransactionManager(ds),new AnnotationTransactionAttributeSource()));var identity=(CustomerIdentityAttestationService)proxy.getProxy();
  var cm=MockMvcBuilders.standaloneSetup(new CustomerIdentityAttestationController(identity)).setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new AuthzIngressFilter("/customers",CUSTOMER,AuthzContract.MAX_BODY_BYTES,keys)).build();
  int suffix=101;for(long id:List.of(800L,901L)){var body=json.writeValueAsBytes(Map.of("documentName",id==800?"合成买方":"合成卖方","documentNumber",synthetic(suffix++),"originalChecked",true));
   accepted(cm.perform(signedFor(CUSTOMER,body,List.of(CustomerIdentityAttestationService.ATTEST),ids,"/customers/"+id+"/identity-attestation",false,"123",HttpMethod.POST)).andReturn());}
  var client=new ListingSigningIdentityClient("pair",lp.getSecret());
  ReflectionTestUtils.setField(client,"customers",new ListingSigningIdentityRpcServiceImpl(new CustomerRpcIdentity(channel,ca),identity));ReflectionTestUtils.setField(client,"studioParties",new StudioSigningIdentityProvider(true,ca,channel,identity,customerDb));
  var pre=new ListingSigningPrecheckService(domain,client);var drafts=new ListingSigningRegistrationService(jdbc,tx.getTransactionManager(),pre);
  writer=new StudioSigningAction(true,la,ch,jdbc,tx.getTransactionManager(),drafts,pre);original=new StudioSigningDraftOriginalController(writer);
  var cmgmt=(com.bkanent.customer.service.CustomerManagementService)ReflectionTestUtils.getField(buyers,"management");
  customerMvc=MockMvcBuilders.standaloneSetup(new com.bkanent.customer.controller.CustomerController(cmgmt,null)).setControllerAdvice(new AuthzRestExceptionHandler())
    .addFilters(new AuthzIngressFilter("/customers",CUSTOMER,AuthzContract.MAX_BODY_BYTES,keys)).build();
  originalMvc=MockMvcBuilders.standaloneSetup(original,new ListingController(management)).setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(la)).build();
  reader=new StudioManagedListingRead(management,ch,la);}
 private static String synthetic(int s){var base="99999919900101"+s;int[] w={7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2};int sum=0;for(int i=0;i<w.length;i++)sum+=(base.charAt(i)-'0')*w[i];return base+"10X98765432".charAt(sum%11);}
 public int draftCount(){return Math.toIntExact(value("SELECT COUNT(*) FROM listing_signing_draft"));}
 public int primaryCount(){return Math.toIntExact(value("SELECT COUNT(*) FROM listing_signing_primary_hold"));}
 public int registrationCount(){return Math.toIntExact(value("SELECT COUNT(*) FROM listing_signing_registration"));}
 public int original(String draft,String work,String run,long version,String actor,List<String> rights)throws Exception{
  var query=List.of(new RequestBinding.QueryParameter("workId",work),new RequestBinding.QueryParameter("runId",run),new RequestBinding.QueryParameter("expectedVersion",""+version));return originalMvc.perform(signedFor(LISTING,new byte[0],rights,ids,"/listings/11/signing/drafts/"+draft,false,actor,HttpMethod.GET,query)).andReturn().getResponse().getStatus();}
 private static String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(UUID.randomUUID().toString().replace("-","").getBytes(StandardCharsets.US_ASCII));}
 private AuthzResponse issue(AuthorizationSnapshot s,List<String> ops,String run,String session,String rid,String hash,String nonce,long n){
  var sh=AuthzCanonicalHash.snapshotHash(s);var ctx=AuthzSignature.sign(new AuthorizationContext(s.actorId(),3,1,sh,ops,AGENT,rid,run,session,"a".repeat(64),hash,nonce,n,n+60,n+300,s.businessIdentities(),AuthzContract.ALGORITHM,KEY_ID,null),authority.getPrivate());
  var fresh=AuthzSignature.sign(new AuthzFreshness(s.actorId(),3,1,AuthorizationStatus.ACTIVE,sh,n,n+30,nonce,AuthzContract.ALGORITHM,KEY_ID,null),authority.getPrivate());return new AuthzResponse(s,ctx,fresh);}
 record Call(Target t,StudioScopedAction.Command c,StudioScopedAction.Delegation d){}
 private Call bind(Target t,List<String> rights){
  long n=Instant.now().getEpochSecond();var ops=t.action().permissions();var snap=AuthzSignature.sign(new AuthorizationSnapshot("123",3,1,false,rights,null,ids,AuthzContract.ALGORITHM,KEY_ID,null),authority.getPrivate());
  var ingress=issue(snap,rights,null,null,"entry","a".repeat(64),nonce(),n);
  var c=new StudioScopedAction.Command(UUID.randomUUID().toString(),t.workId(),t.runId(),"session",t.action(),""+t.listingId(),t.listingVersion(),payloadHash(t.listingId(),t.listingVersion(),t.buyerProfileId()),AuthzCanonicalHash.signedResponseHash(ingress));
  var child=new ExecutionBinding(AGENT,"123",c.runId(),c.sessionId(),ops,ingress.context().requestHash(),c.digest(),"a".repeat(64),"bind",nonce(),n,n+29,AuthzContract.ALGORITHM);
  var b=issue(snap,ops,c.runId(),c.sessionId(),"bind",AuthzCanonicalHash.executionBindingRequestHash(ingress,child),child.nonce(),n);
  var ds=t.action().requiresDayStore()?new StudioScopedAction.DayStore(ListingRegistrationDayStoreReceipt.businessDate(Instant.now()).toString(),new ListingRegistrationDayStoreReceipt.Store(11,77,7,2),new ListingRegistrationDayStoreReceipt.Store(22,88,8,1)):null;
  var g=StudioScopedAction.issue(c,ingress,child,b,Instant.ofEpochSecond(n),n+28,KEY_ID,authority.getPrivate(),ds,"a".repeat(64));return new Call(t,c,new StudioScopedAction.Delegation(ingress,child,b,g.issuerProof()));}
 private Fact execute(Call f){var env=sign("studio",transportKey.getBytes(StandardCharsets.UTF_8),LISTING,AGENT,RagOperation.SUBMIT,f.c.requestId(),f.c.digest(),"123",f.d.deadline());return writer.execute(f.t,f.c,f.d,env).fact();}
 private Fact read(Call f){var a=f.d.ingress();var req=new Read(UUID.randomUUID().toString(),f.t,AuthzCanonicalHash.signedResponseHash(a));var env=sign("studio",transportKey.getBytes(StandardCharsets.UTF_8),LISTING,AGENT,RagOperation.READ,req.requestId(),req.digest(),"123",deadline(a));return writer.read(req,env,a).fact();}
 static List<String> rights(StudioScopedAction.Action a){var r=new ArrayList<>(a.permissions());r.add("customer.read");return List.copyOf(r);}
 void verifyOriginal()throws Exception{
  var lr=accepted(originalMvc.perform(signedFor(LISTING,new byte[0],List.of("listing.read"),ids,"/listings/11",false,"123",HttpMethod.GET)).andReturn());assertEquals(11,lr.path("id").asLong());
  var cr=accepted(customerMvc.perform(signedFor(CUSTOMER,new byte[0],List.of("customer.read"),ids,"/customers/800",false,"123",HttpMethod.GET,List.of(new RequestBinding.QueryParameter("profileType","CUSTOMER")))).andReturn());assertEquals(800,cr.path("profile").path("id").asLong());
  var pre=StudioScopedAction.Action.SIGNING_PRECHECK;var draft=StudioScopedAction.Action.SIGNING_DRAFT;
  var t=new Target("work-check","run-check",pre,11,5,800);var call=bind(t,rights(pre));
  assertEquals("IDENTITIES_PRECHECKED",execute(call).status());assertEquals(read(call),execute(call));assertEquals(0,draftCount());
  var dt=new Target("work-draft","run-draft",draft,11,5,800);var dc=bind(dt,rights(draft));
  var f=execute(dc);assertEquals("DRAFT",f.status());assertEquals(f,execute(bind(dt,rights(draft))));assertEquals(f,read(dc));
  assertEquals(1,draftCount());assertEquals(0,registrationCount());assertEquals(0,primaryCount());
  assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_draft_day_store_origin WHERE attributed_store_org_id=77 AND current_store_org_id=88 AND ingress_body_hash='"+"a".repeat(64)+"'"));
  assertEquals(200,original(f.draftId(),dt.workId(),dt.runId(),5,"123",rights(draft)));
  assertNotEquals(200,original(f.draftId(),"other-work",dt.runId(),5,"123",rights(draft)));
  assertNotEquals(200,original(f.draftId(),dt.workId(),dt.runId(),4,"123",rights(draft)));
  assertNotEquals(200,original(f.draftId(),dt.workId(),dt.runId(),5,"321",rights(draft)));
  assertThrows(AuthzException.class,()->execute(bind(dt,draft.permissions())));
  var outdated=new Target("work-old","run-old",draft,11,4,800);assertThrows(AuthzException.class,()->execute(bind(outdated,rights(draft))));
  // 模拟原件记录失败：原草稿、日归属与受限回执必须全部回滚，再用同一原请求继续。
  var rollbackTarget=new Target("work-rollback","run-rollback",draft,11,5,800);
  jdbc.execute("ALTER TABLE listing_signing_draft_day_store_origin ADD CONSTRAINT deny_this_origin CHECK(command_id<>'"+rollbackTarget.businessKey()+"')");
  assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->execute(bind(rollbackTarget,rights(draft))));
  assertEquals(1,draftCount());assertEquals(0,value("SELECT COUNT(*) FROM listing_command_receipt WHERE request_id='"+rollbackTarget.businessKey()+"'"));
  jdbc.execute("ALTER TABLE listing_signing_draft_day_store_origin DROP CONSTRAINT deny_this_origin");
  var pool=java.util.concurrent.Executors.newFixedThreadPool(2);var start=new java.util.concurrent.CountDownLatch(1);
  try{
   var c1=bind(rollbackTarget,rights(draft));var c2=bind(rollbackTarget,rights(draft));
   var first=pool.submit(()->{start.await();return execute(c1);});var second=pool.submit(()->{start.await();return execute(c2);});start.countDown();
   assertEquals(first.get(12,java.util.concurrent.TimeUnit.SECONDS),second.get(12,java.util.concurrent.TimeUnit.SECONDS));
   assertEquals(2,draftCount());assertEquals(0,primaryCount());assertEquals(0,registrationCount());
  }finally{pool.shutdownNow();}
  customerDb.update("UPDATE customer_profile_creation_origin SET company_id=900 WHERE profile_id=800");
  assertThrows(AuthzException.class,()->execute(bind(dt,rights(draft))));assertThrows(AuthzException.class,()->read(dc));
  assertNotEquals(200,original(f.draftId(),dt.workId(),dt.runId(),5,"123",rights(draft)));
  customerDb.update("UPDATE customer_profile_creation_origin SET company_id=100 WHERE profile_id=800");
  customerDb.update("UPDATE customer_profile SET identity_revision=1 WHERE id=800");
  assertThrows(AuthzException.class,()->execute(bind(dt,rights(draft))));assertThrows(AuthzException.class,()->read(dc));
  assertNotEquals(200,original(f.draftId(),dt.workId(),dt.runId(),5,"123",rights(draft)));assertEquals(2,draftCount());assertEquals(0,primaryCount());}
 public static void main(String[] args)throws Exception{try(var f=open(Path.of(args[0]).toAbsolutePath(),Map.of())){f.verifyOriginal();}System.out.println("STUDIO_V3_SIGNING_TWO_REAL_DOMAINS_PRECHECK_DRAFT_REPLAY_ORIGINAL_HTTP_BEIJING_DAY_NO_HOLD_OK");}
}
