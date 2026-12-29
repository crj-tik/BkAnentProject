package com.bkanent.listing.rag;

import com.bkanent.auth.authorization.SalesRateAuthFixture;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.*;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.listing.service.*;
import com.fasterxml.jackson.databind.*;
import org.apache.dubbo.config.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.math.BigDecimal;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static com.bkanent.auth.authorization.SalesRateAuthFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 实际授权提供方、签名HTTP、真实签约/冻结/审核/过户事务；客户身份仅现有合成依赖替身。 */
public final class SalesRateComposedAcceptance {
    static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    private static String nonce(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    static String id(String prefix){return prefix+"-"+UUID.randomUUID();}
    static MockHttpServletRequestBuilder signed(AuthAuthorizationRpcService auth,SalesRateAuthFixture fx,long actor,String method,String path,String content){
        URI uri=URI.create(path);String token=fx.token(actor);byte[] body=content.getBytes(StandardCharsets.UTF_8);
        long now=Instant.now().getEpochSecond();String hash=AuthzCanonicalHash.bodyHash(body);
        var b=new RequestBinding("gateway","listing-master-service",method,uri.getPath(),uri.getPath(),AuthzWireCodec.parseQuery(uri.getRawQuery()),
            UUID.randomUUID().toString(),null,null,hash,hash,nonce(),now,now+60);
        var p=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,b.requestId(),
                AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+60,AuthzContract.ALGORITHM,GATEWAY,null),fx.gateway.getPrivate());
        var a=auth.resolveRequestAuthorization(token,b,p);
        var builder=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(HttpMethod.valueOf(method),uri)
            .header("Authorization","Bearer "+token).header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
            .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(a));
        if(body.length!=0)builder.contentType(MediaType.APPLICATION_JSON).content(body);
        return builder;
    }
    private static int port()throws Exception{try(var s=new ServerSocket(0,1,InetAddress.getByName("::1"))){return s.getLocalPort();}}
    static final class NativeAuth implements AutoCloseable{
        final ServiceConfig<AuthAuthorizationRpcService> service;
        final ReferenceConfig<AuthAuthorizationRpcService> reference;
        final AuthAuthorizationRpcService auth;
        NativeAuth(SalesRateAuthFixture fx)throws Exception{
            int port=port();var app=new ApplicationConfig("sales34-composed-isolated");app.setQosEnable(false);app.setEnableFileCache(false);app.setMetadataServicePort(port());
            var protocol=new ProtocolConfig("dubbo",port);
            service=new ServiceConfig<>();service.setApplication(app);service.setRegistry(new RegistryConfig("N/A"));
            service.setRegister(false);service.setProtocol(protocol);service.setScope("remote");service.setGroup("authorization");service.setVersion("1.0");
            service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");service.setInterface(AuthAuthorizationRpcService.class);service.setRef(fx.provider);service.export();
            var url=service.getExportedUrls().stream().filter(u->"dubbo".equals(u.getProtocol())).findFirst().orElseThrow();
            assertTrue(InetAddress.getByName(url.getHost()).isLoopbackAddress());
            assertTrue(InetAddress.getByName(url.getParameter("bind.ip")).isLoopbackAddress());
            reference=new ReferenceConfig<>();reference.setApplication(app);reference.setRegistry(new RegistryConfig("N/A"));
            reference.setInterface(AuthAuthorizationRpcService.class);reference.setGroup("authorization");reference.setVersion("1.0");
            reference.setInjvm(false);reference.setScope("remote");reference.setRetries(0);reference.setTimeout(3000);reference.setCheck(true);reference.setParameters(Map.of("serialization","fastjson2ctor"));
            reference.setUrl("dubbo://[::1]:"+port+"/"+AuthAuthorizationRpcService.class.getName());auth=reference.get();
        }
        @Override public void close(){reference.destroy();service.unexport();}
    }
    private static JsonNode accepted(MockMvc mvc,MockHttpServletRequestBuilder call)throws Exception{
        var response=mvc.perform(call).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());
        var envelope=JSON.readTree(response.getContentAsString());assertTrue(envelope.path("success").asBoolean(),envelope.toString());
        assertEquals("no-store",response.getHeader("Cache-Control"));return envelope.path("data");
    }
    private static void reject(MockMvc mvc,MockHttpServletRequestBuilder call,int expected)throws Exception{
        var response=mvc.perform(call).andReturn().getResponse();
        assertEquals(expected,response.getStatus(),response.getContentAsString());
    }
    static class Registration extends ListingSigningRegistrationTest {
        final SalesRateAuthFixture fx;final AuthAuthorizationRpcService auth;
        Registration(SalesRateAuthFixture f,AuthAuthorizationRpcService a){fx=f;auth=a;}
        @Override MockHttpServletRequestBuilder signedFor(String audience,byte[] body,List<String> ignoredPermissions,Map<String,Long> ignoredIds,
                String path,boolean ignoredAdmin,String actor,HttpMethod method,List<RequestBinding.QueryParameter> params){
            // 既有签约/办结测试入口仍正常调用，但所有权限改从真实 Auth 当前角色来，不接受测试传进的授权身份。
            String extra=params.isEmpty()?"":"?"+params.stream().map(v->v.name()+"="+v.value()).collect(java.util.stream.Collectors.joining("&"));
            return SalesRateComposedAcceptance.signed(auth,fx,Long.parseLong(actor),method.name(),path+extra,new String(body,StandardCharsets.UTF_8));
        }
    }
    static final class Flow implements AutoCloseable {
        final SalesRateAuthFixture fx;final AuthAuthorizationRpcService auth; final Registration base;
        final JdbcTemplate j;final ListingCommissionRateService rates;final ListingCommissionTerms terms;
        final ListingCommissionService ledger;final ListingSalesEventOutbox outbox;
        final MockMvc rateHttp,signHttp,dualHttp,feeHttp;
        final AtomicInteger scopeCalls=new AtomicInteger(),dayCalls=new AtomicInteger(),freezeCalls=new AtomicInteger();
        Flow(SalesRateAuthFixture fx,AuthAuthorizationRpcService auth)throws Exception{
            this(fx,auth,null);
        }
        Flow(SalesRateAuthFixture fx,AuthAuthorizationRpcService auth,Path persistentDb)throws Exception{
            this.fx=fx;this.auth=auth;base=new Registration(fx,auth);
            if(persistentDb==null)base.setUp();
            else {
                var ds=new org.h2.jdbcx.JdbcDataSource();
                ds.setURL("jdbc:h2:file:"+persistentDb.toAbsolutePath()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
                ds.setUser("sa");ds.setPassword("");
                base.setUp(Path.of(".."),ds);
            }
            base.createApplications();base.registrationSetup();base.authority=fx.authority;base.setupSigning();j=base.jdbc;
            ((com.bkanent.listing.config.ListingSigningReviewScopeProperties)ReflectionTestUtils.getField(base,"reviewScope")).setQueueCompanyIds(Set.of(COMPANY));
            ((com.bkanent.listing.config.ListingTransferReviewScopeProperties)ReflectionTestUtils.getField(base,"transferScope")).setQueueCompanyIds(Set.of(COMPANY));
            // 实际既有迁移（H2仅存储引擎适配），原源成交/候补表在既有回归保持完整。
            ReflectionTestUtils.invokeMethod(base,"installSingleSubmissionStore");
            ReflectionTestUtils.invokeMethod(base,"installDraftStoreTable");
            install("20261215_listing_signing_collab_registration_day_store_origin");
            install("20261215_listing_signing_single_resubmission_day_store_origin");
            install("20261228_listing_commission_terms");install("20261228_listing_commission_ledger");
            install("20261229_listing_commission_refunds"); // 当前新版净额投影依赖真实受管退款账。
            install("20261225_hr_local_partial_prepare");install("20261228_listing_hr_commission_handler");
            install("20261210_listing_signing_buyer_confirmation");install("20261210_listing_signing_seller_confirmation");
            installTable("20261222_listing_hr_case_storage","listing_hr_unsigned_signing_handler");
            installTable("20261222_listing_hr_case_storage","listing_hr_collaboration_buyer_handler");
            install("20261228_listing_commission_rate_plan");
            Map<String,PublicKey> keys=Map.of(KEY_ID,fx.authority.getPublic());
            var rateClient=new ListingCommissionRateAuthClient((t,b,d,c,p)->{
                scopeCalls.incrementAndGet();if(t.mode()==ListingCommissionRateStoreReceipt.Mode.FREEZE_CHECK)freezeCalls.incrementAndGet();
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return auth.checkListingCommissionRateStore(t,b,d,c,p);
            },RATE,fx.rateKey.getPrivate(),keys,Clock.systemUTC());
            var beans=new StaticListableBeanFactory(Map.of("nativeRate",rateClient));
            rates=new ListingCommissionRateService(j,base.tx.getTransactionManager(),beans.getBeanProvider(ListingCommissionRateAuthority.class));
            ReflectionTestUtils.setField(rates,"enabled",true);
            terms=new ListingCommissionTerms(j);ReflectionTestUtils.setField(terms,"freezeEnabled",true);
            ReflectionTestUtils.invokeMethod(base,"installSalesEvents",terms);
            outbox=(ListingSalesEventOutbox)ReflectionTestUtils.getField(base,"salesEventFixture");
            var reg=(ListingSigningRegistrationService)ReflectionTestUtils.getField(base,"registrationForDraftStore");
            ReflectionTestUtils.setField(reg,"commissionTerms",terms);ReflectionTestUtils.setField(reg,"commissionRates",rates);
            reg.setSigningDraftDayStore(new ListingSigningDraftDayStoreProvenance(j,auth::checkListingSigningDraftDayStore,DAY,fx.dayKey.getPrivate(),keys,Clock.systemUTC()));
            reg.setSingleSigningSubmissionDayStore(new ListingSingleSigningSubmissionDayStoreProvenance(j,(t,b,d,c,p)->{
                dayCalls.incrementAndGet();assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return auth.checkListingSingleSigningSubmissionDayStore(t,b,d,c,p);
            },DAY,fx.dayKey.getPrivate(),keys,Clock.systemUTC()));
            reg.setSingleSigningResubmissionDayStore(new ListingSingleSigningResubmissionDayStoreProvenance(j,
                auth::checkListingSingleSigningResubmissionDayStore,DAY,fx.dayKey.getPrivate(),keys,Clock.systemUTC()));
            // 这里无HR交接，使用既有佣金实际原侧来源的受控替身，不把此测试宣称为HR跨域验收。
            ListingCommissionAuthority original=new ListingCommissionAuthority(){
                @Override public Handler currentHandler(Target t){return new Handler(t.originalActor(),t.originalBroker());}
                // 仅本合成无HR前件的场景；实际中央HR另用独立真链验收。
                @Override public Handler currentRefundHandler(Target t,boolean write){return currentHandler(t);}
            };
            var commissionBeans=new StaticListableBeanFactory(Map.of("originalHandler",original));
            ledger=new ListingCommissionService(j,base.tx.getTransactionManager(),terms,
                commissionBeans.getBeanProvider(ListingCommissionAuthority.class),commissionBeans.getBeanProvider(ListingCommissionManagerAuthority.class));
            ReflectionTestUtils.setField(ReflectionTestUtils.getField(base,"transferCompletionFixture"),"commission",ledger);
            ReflectionTestUtils.setField(ledger,"salesEvents",outbox);
            signHttp=(MockMvc)ReflectionTestUtils.getField(base,"signing");
            rateHttp=controller(new ListingCommissionRateController(rates));feeHttp=controller(new ListingCommissionController(ledger));
            // 双经纪配对是真实 Auth 调用；客户核验仅现有合成夹具的合同双方。
            var pairKey=Files.createTempFile("sales34-isolated-pair-",".pem");ListingSigningBrokerPairClient pair;
            try{
                Files.writeString(pairKey,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(fx.pairKey.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
                pair=new ListingSigningBrokerPairClient(props(),PAIR,pairKey.toString());
            }finally{Files.deleteIfExists(pairKey);}
            ReflectionTestUtils.setField(pair,"signingBrokerPairAuthRpc",auth);
            var old=new ListingSigningCollaborationHttpTest();old.jdbc=j;old.tx=base.tx;old.domain=base.domain;old.json=base.json;old.authority=fx.authority;
            ReflectionTestUtils.invokeMethod(old,"setupPairAndIdentityProofs");ReflectionTestUtils.invokeMethod(old,"enableRegistrationProof");
            var identity=(ListingSigningIdentityClient)ReflectionTestUtils.getField(old,"identity");
            var collab=new ListingSigningCollaborationService(j,base.tx.getTransactionManager(),pair,identity,true);
            ReflectionTestUtils.setField(collab,"commissionTerms",terms);ReflectionTestUtils.setField(collab,"commissionRates",rates);
            ReflectionTestUtils.setField(collab,"salesEvents",outbox);
            collab.setCollaborationRegistrationDayStore(new ListingCollaborationRegistrationDayStoreProvenance(j,(t,b,d,c,p)->{
                dayCalls.incrementAndGet();assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return auth.checkListingCollaborationRegistrationDayStore(t,b,d,c,p);
            },DAY,fx.dayKey.getPrivate(),keys,Clock.systemUTC()));
            dualHttp=controller(new ListingSigningCollaborationController(collab,null));
        }
        private ListingAuthorizationProperties props(){var p=new ListingAuthorizationProperties();p.setEnabled(true);p.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(fx.authority.getPublic())));return p;}
        MockMvc controller(Object... controllers){return MockMvcBuilders.standaloneSetup(controllers).setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props())).build();}
        void install(String name)throws Exception{
            String ddl=Files.readString(Path.of("../sql/migrations/"+name+".sql"));
            executeDdl(ddl);
        }
        private void installTable(String name,String table)throws Exception{
            String ddl=Files.readString(Path.of("../sql/migrations/"+name+".sql"));
            var m=java.util.regex.Pattern.compile("CREATE TABLE IF NOT EXISTS "+table+"\\s*\\([\\s\\S]+?;").matcher(ddl);
            assertTrue(m.find(),table);executeDdl(m.group());
        }
        private void executeDdl(String ddl){ddl=ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                 .replaceAll(" ENGINE=InnoDB[^;]*","").replaceAll("(?m),?\\s*KEY (?:idx_|ix_)[a-zA-Z0-9_]+\\([^)]*\\)","")
                 .replaceAll("UNIQUE KEY ([a-zA-Z0-9_]+)\\s*\\(","CONSTRAINT $1 UNIQUE (");
            for(String statement:ddl.split(";(?=\\n|$)"))if(!statement.isBlank())j.execute(statement);
        }
        MockHttpServletRequestBuilder call(long actor,String method,String path,String body){return signed(auth,fx,actor,method,path,body);}
        String body(Object data)throws Exception{return JSON.writeValueAsString(data);}
        JsonNode get(MockMvc mvc,long actor,String path)throws Exception{return accepted(mvc,call(actor,"GET",path,""));}
        JsonNode post(MockMvc mvc,long actor,String path,Object data)throws Exception{return accepted(mvc,call(actor,"POST",path,body(data)));}
        void deny(MockMvc mvc,long actor,String method,String path,Object data,int status)throws Exception{reject(mvc,call(actor,method,path,data==null?"":body(data)),status);}
        int count(String table){return j.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
        String draft()throws Exception{
            var r=post(signHttp,SELLER,"/listings/11/signing/drafts",Map.of("buyerProfileId",9,"expectedVersion",5,"requestId",id("draft")));
            return r.path("draftId").asText();
        }
        String collab()throws Exception{
            String root="/listings/11/signing/collaborations";
            var r=post(dualHttp,SELLER,root,Map.of("buyerUserId",BUYER,"expectedListingVersion",5,"requestId",id("invite")));
            String co=r.path("collaborationId").asText(),path=root+"/"+co;
            post(dualHttp,BUYER,path+"/buyer-confirmation",Map.of("buyerProfileId",902,"expectedCollaborationVersion",1,"requestId",id("buyer")));
            post(dualHttp,SELLER,path+"/seller-confirmation",Map.of("expectedCollaborationVersion",1,"requestId",id("seller")));
            return co;
        }
        String rateRoot(String kind,String ref){return "/listings/11/signing/fee-rates/"+kind+"/"+ref;}
        String registerPath(String kind,String ref){return "DRAFT".equals(kind)?"/listings/11/signing/drafts/"+ref+"/submit":"/listings/11/signing/collaborations/"+ref+"/registration";}
        Map<String,Object> declaration(String kind,String hash,String key,String amount){
            var d=new LinkedHashMap<String,Object>();d.put("requestId",key);d.put("signedConfirmed",true);
            d.put("signedAt","2026-12-01T09:00:00Z");d.put("declaredPriceYuan",new BigDecimal(amount));d.put("evidenceNote","合成签约声明");
            if("COLLABORATION".equals(kind))d.put("expectedCollaborationVersion",1);
            if(hash!=null)d.put("commissionRatePlanHash",hash);return d;
        }
        JsonNode plan(long actor,String root)throws Exception{return get(rateHttp,actor,root+"/v1");}
        Map<String,Object> requestBody(long version,int rate,String key){return Map.of("requestId",key,"expectedVersion",version,"rateBps",rate,"reason","合成费率调整");}
        Map<String,Object> reviewBody(JsonNode receipt,boolean approved,String key){return Map.of("requestId",key,"expectedVersion",receipt.path("resultingVersion").asLong(),"proposalHash",receipt.path("proposalHash").asText(),"approved",approved,"reason","合成经理核对");}
        String requestPath(String root,String side){return root+"/"+side+"/request/v1";}
        String reviewPath(JsonNode r){return "/listings/commission-rate-reviews/"+r.path("proposalId").asText()+"/review/v1";}
        String detailPath(JsonNode r){return "/listings/commission-rate-reviews/"+r.path("proposalId").asText()+"/v1";}
        JsonNode side(JsonNode plan,String side){for(var p:plan.path("sides"))if(p.path("side").asText().equals(side))return p;throw new AssertionError("缺少独立侧别"+plan);}
        void frozen(JsonNode r,int buyer,int seller,String amount){
            var row=j.queryForMap("SELECT buyer_rate_bps,seller_rate_bps,base_amount_yuan FROM listing_commission_terms WHERE signing_id=? ORDER BY terms_version DESC LIMIT 1",r.path("signingId").asText());
            assertEquals(buyer,row.get("buyer_rate_bps"));assertEquals(seller,row.get("seller_rate_bps"));assertEquals(0,new BigDecimal(amount).compareTo((BigDecimal)row.get("base_amount_yuan")));
            assertEquals(1,count("listing_commission_rate_frozen"));assertEquals(1,count("listing_signing_registration"));assertEquals(1,count("listing_signing_primary_hold"));
        }
        void confirmComplete(JsonNode r,int buyer,int seller,String amount)throws Exception {
            completeAt(r,buyer,seller,amount,"2026-12-02T09:00:00Z");
        }
        JsonNode completeAt(JsonNode r,int buyer,int seller,String amount,String actualTransferredAt)throws Exception {
            String signing=r.path("signingId").asText();var approve=base.approveTradeRehearsal(r);
            // 走当前公司待审材料及正式办结，不能用旧管理员测试夹具读取退回后/办结后已出队的当前视图。
            var scope=(com.bkanent.listing.config.ListingTransferReviewScopeProperties)ReflectionTestUtils.getField(base,"transferScope");
            scope.setCompletionEnabled(true);
            String reviewRoot="/listings/11/signing/registrations/"+signing;
            var submitEvidence=(MockHttpServletRequestBuilder)ReflectionTestUtils.invokeMethod(base,"transfer",r,approve,id("actual-evidence"),0L,
                "合成真实过户依据","",actualTransferredAt,Long.toString(SELLER),List.of("listing.transfer.evidence.write.own"));
            accepted(signHttp,submitEvidence);
            var pending=get(signHttp,TRANSFER_REVIEW,reviewRoot+"/transfer-review/current");assertEquals("SUBMITTED",pending.path("status").asText());
            var complete=(MockHttpServletRequestBuilder)ReflectionTestUtils.invokeMethod(base,"completeTransfer",r,pending,id("actual-complete"),
                "合成独立过户办结",Long.toString(TRANSFER_REVIEW),false,List.of("listing.transfer.evidence.review.read","listing.transfer.complete"));
            var done=accepted(signHttp,complete);assertEquals("TRANSFER_COMPLETED",done.path("originalStatus").asText());
            assertEquals(done,get(signHttp,TRANSFER_REVIEW,reviewRoot+"/transfer-review/completion"));
            assertEquals(1,count("listing_commission_generation"));assertEquals(2,count("listing_commission_side"));
            var rows=j.queryForList("SELECT fee_side,rate_bps,amount_yuan FROM listing_commission_side WHERE signing_id=?",signing);
            for(var fee:rows){
                int rate="BUYER".equals(fee.get("fee_side"))?buyer:seller;assertEquals(rate,fee.get("rate_bps"));
                var expected=new BigDecimal(amount).multiply(BigDecimal.valueOf(rate)).movePointLeft(4).setScale(2,java.math.RoundingMode.HALF_UP);
                assertEquals(0,expected.compareTo((BigDecimal)fee.get("amount_yuan")));
            }
            assertEquals(1,j.queryForObject("SELECT COUNT(*) FROM listing_sales_event_outbox WHERE event_kind='SIGNED' AND fact_ref=?",Integer.class,signing));
            assertEquals(1,countEvent("TRANSFER_COMPLETED"));return done;
        }
        int countEvent(String kind){return j.queryForObject("SELECT COUNT(*) FROM listing_sales_event_outbox WHERE event_kind=?",Integer.class,kind);}
        @Override public void close(){base.close();}
    }
    private static void defaults(SalesRateAuthFixture fx,AuthAuthorizationRpcService auth)throws Exception{
        try(var f=new Flow(fx,auth)){
            String kind="DRAFT",ref=f.draft(),root=f.rateRoot(kind,ref),submit=f.registerPath(kind,ref);var plan=f.plan(SELLER,root);
            assertTrue(plan.path("ready").asBoolean());assertTrue(plan.path("planHash").isNull());
            for(String side:List.of("BUYER","SELLER")){
                var s=f.side(plan,side);assertEquals("DEFAULT",s.path("status").asText());assertEquals(150,s.path("rateBps").asInt());assertEquals(0,s.path("version").asLong());
            }
            for(long a:new long[]{BUYER,OTHER,OUTSIDE,UNPRIVILEGED})f.deny(f.rateHttp,a,"GET",root+"/v1",null,403);
            var input=f.declaration(kind,null,id("default-submit"),"320.25");
            var r=f.post(f.signHttp,SELLER,submit,input);assertEquals(r,f.post(f.signHttp,SELLER,submit,input));
            f.frozen(r,150,150,"320.25");
            assertEquals(0,f.count("listing_commission_rate_proposal"));assertEquals(0,f.count("listing_commission_rate_action"));
            f.deny(f.rateHttp,SELLER,"POST",f.requestPath(root,"BUYER"),f.requestBody(0,175,id("after-signed")),409);
            assertTrue(f.plan(SELLER,root).path("frozen").asBoolean());
            assertTrue(f.dayCalls.get()>0);assertTrue(f.scopeCalls.get()>=2);assertEquals(0,f.freezeCalls.get());
        }
        System.out.println("SALES34_DEFAULT_SIGNED_NO_MANAGER_ACTION_NATIVE_AUTH_OK");
    }
    private static void singleAdjusted(SalesRateAuthFixture fx,AuthAuthorizationRpcService auth)throws Exception{
        try(var f=new Flow(fx,auth)){
            String kind="DRAFT",ref=f.draft(),root=f.rateRoot(kind,ref),submit=f.registerPath(kind,ref);
            var bInput=f.requestBody(0,175,id("single-buyer-up"));var b=f.post(f.rateHttp,SELLER,f.requestPath(root,"BUYER"),bInput);
            assertEquals(b,f.post(f.rateHttp,SELLER,f.requestPath(root,"BUYER"),bInput));
            var altered=f.requestBody(0,176,bInput.get("requestId").toString());
            f.deny(f.rateHttp,SELLER,"POST",f.requestPath(root,"BUYER"),altered,409);
            var s=f.post(f.rateHttp,SELLER,f.requestPath(root,"SELLER"),f.requestBody(0,120,id("single-seller-down")));
            assertNotEquals(b.path("proposalId"),s.path("proposalId"));
            for(long a:new long[]{MANAGER_B,OUTSIDE})f.deny(f.rateHttp,a,"GET",f.detailPath(b),null,403);
            f.deny(f.rateHttp,UNPRIVILEGED,"POST",f.reviewPath(b),f.reviewBody(b,true,id("no-role")),403);
            assertTrue(f.get(f.rateHttp,MANAGER_A,f.detailPath(b)).path("canReview").asBoolean());
            var reviewBody=f.reviewBody(b,true,id("single-buyer-approval"));
            var approved=f.post(f.rateHttp,MANAGER_A,f.reviewPath(b),reviewBody);
            assertEquals(approved,f.post(f.rateHttp,MANAGER_A,f.reviewPath(b),reviewBody));
            String pendingHash=f.plan(SELLER,root).path("planHash").asText();
            var input=f.declaration(kind,pendingHash,id("pending-sing"),"320.25");
            f.deny(f.signHttp,SELLER,"POST",submit,input,409);assertEquals(0,f.count("listing_signing_registration"));assertEquals(0,f.count("listing_commission_rate_frozen"));
            // 审核和签约都进入同一房源锁；旧待审计划摘要绝不能因迟到审批被放行。
            var barrier=new CyclicBarrier(2);var executor=Executors.newFixedThreadPool(2);
            JsonNode approvedSeller;
            try{
                var approval=executor.submit(()->{barrier.await(5,TimeUnit.SECONDS);return f.post(f.rateHttp,MANAGER_A,f.reviewPath(s),f.reviewBody(s,true,id("race-approve")));});
                var signing=executor.submit(()->{barrier.await(5,TimeUnit.SECONDS);return f.signHttp.perform(f.call(SELLER,"POST",submit,f.body(input))).andReturn().getResponse();});
                approvedSeller=approval.get(15,TimeUnit.SECONDS);var rejection=signing.get(15,TimeUnit.SECONDS);
                assertEquals(409,rejection.getStatus(),rejection.getContentAsString());
            }finally{executor.shutdownNow();}
            assertEquals("APPROVED",approvedSeller.path("status").asText());assertEquals(0,f.count("listing_signing_registration"));assertEquals(0,f.count("listing_signing_primary_hold"));
            var exact=f.plan(SELLER,root);assertTrue(exact.path("ready").asBoolean());assertNotEquals(pendingHash,exact.path("planHash").asText());
            var good=f.declaration(kind,exact.path("planHash").asText(),id("same-person-signed"),"320.25");
            var r=f.post(f.signHttp,SELLER,submit,good);assertEquals(r,f.post(f.signHttp,SELLER,submit,good));
            var wrong=new LinkedHashMap<>(good);wrong.put("commissionRatePlanHash","a".repeat(64));
            f.deny(f.signHttp,SELLER,"POST",submit,wrong,409);
            f.frozen(r,175,120,"320.25");assertEquals(2,f.freezeCalls.get());
            f.deny(f.rateHttp,MANAGER_A,"POST",f.reviewPath(s),f.reviewBody(s,true,id("late")),409);
            assertEquals(approved,f.post(f.rateHttp,MANAGER_A,f.reviewPath(b),reviewBody));
            // 原合同补正只能追加金额版本，银行费率与原审批事实不变化。
            String initial=f.j.queryForObject("SELECT terms_hash FROM listing_commission_terms WHERE terms_version=1",String.class);
            var returned=(MockHttpServletRequestBuilder)ReflectionTestUtils.invokeMethod(f.base,"returnRequest",r,id("signed-return"),1L,"合成金额更正",Long.toString(SIGN_RETURN),List.of("listing.signing.return"));
            accepted(f.signHttp,returned);
            String correction="/listings/11/signing/registrations/"+r.path("signingId").asText()+"/resubmit";
            f.post(f.signHttp,SELLER,correction,Map.of("holdId",r.path("holdId").asText(),"reason","合成金额补正",
                "expectedRegistrationRevision",2,"declaration",f.declaration(kind,null,id("corrected"),"375.01")));
            assertEquals(2,f.count("listing_commission_terms"));assertEquals(initial,f.j.queryForObject("SELECT terms_hash FROM listing_commission_terms WHERE terms_version=1",String.class));
            f.frozen(r,175,120,"375.01");f.confirmComplete(r,175,120,"375.01");
            assertEquals(1,f.countEvent("SIGNING_CORRECTED"));assertEquals(0,f.countEvent("COMMISSION_CONFIRMED"));
            var fees=f.get(f.feeHttp,SELLER,"/listings/commissions/mine/v1").path("items");
            assertEquals(2,fees.size());
            for(var fee:fees){
                String path="/listings/commissions/"+fee.path("commissionId").asText()+"/confirm/v1";
                var confirmation=Map.of("requestId",id("same-person-confirm"),"expectedVersion",fee.path("version").asLong(),"commissionDataHash",fee.path("commissionDataHash").asText(),"confirmDecision",true);
                var receipt=f.post(f.feeHttp,SELLER,path,confirmation);assertEquals(receipt,f.post(f.feeHttp,SELLER,path,confirmation));
            }
            assertEquals(2,f.countEvent("COMMISSION_CONFIRMED"));
            ReflectionTestUtils.invokeMethod(f.base,"testSalesEventDelivery",5);
        }
        System.out.println("SALES34_SINGLE_TWO_SIDES_RACE_FIXED_FEES_CORRECTION_COMPLETION_EVENT_OK");
    }
    private static void dualAdjusted(SalesRateAuthFixture fx,AuthAuthorizationRpcService auth)throws Exception{
        try(var f=new Flow(fx,auth)){
            String kind="COLLABORATION",ref=f.collab(),root=f.rateRoot(kind,ref),submit=f.registerPath(kind,ref);
            f.deny(f.rateHttp,SELLER,"POST",f.requestPath(root,"BUYER"),f.requestBody(0,210,id("buyer-not-owner")),403);
            f.deny(f.rateHttp,BUYER,"POST",f.requestPath(root,"SELLER"),f.requestBody(0,110,id("seller-not-owner")),403);
            var b=f.post(f.rateHttp,BUYER,f.requestPath(root,"BUYER"),f.requestBody(0,210,id("dual-buyer-up")));
            var s=f.post(f.rateHttp,SELLER,f.requestPath(root,"SELLER"),f.requestBody(0,110,id("dual-seller-down")));
            String queue="/listings/commission-rate-reviews/store/v1?limit=20";
            var sameBuyer=f.get(f.rateHttp,MANAGER_B,queue).path("items");
            var sameSeller=f.get(f.rateHttp,MANAGER_A,queue).path("items");
            assertEquals(1,sameBuyer.size());assertEquals(b.path("proposalId"),sameBuyer.get(0).path("proposalId"));
            assertEquals(1,sameSeller.size());assertEquals(s.path("proposalId"),sameSeller.get(0).path("proposalId"));
            assertTrue(f.get(f.rateHttp,OUTSIDE,queue).path("items").isEmpty());
            f.deny(f.rateHttp,MANAGER_A,"POST",f.reviewPath(b),f.reviewBody(b,true,id("wrong-store-b")),403);
            f.deny(f.rateHttp,MANAGER_B,"POST",f.reviewPath(s),f.reviewBody(s,true,id("wrong-store-s")),403);
            var firstSellerReview=f.reviewBody(s,true,id("dual-s-approved"));
            var firstSellerReceipt=f.post(f.rateHttp,MANAGER_A,f.reviewPath(s),firstSellerReview);
            var rejected=f.post(f.rateHttp,MANAGER_B,f.reviewPath(b),f.reviewBody(b,false,id("dual-b-rejected")));
            assertEquals("REJECTED",rejected.path("status").asText());
            var bad=f.declaration(kind,f.plan(SELLER,root).path("planHash").asText(),id("dual-not-yet-approved"),"310.60");
            f.deny(f.dualHttp,SELLER,"POST",submit,bad,409);
            var reset=f.post(f.rateHttp,BUYER,f.requestPath(root,"BUYER"),f.requestBody(rejected.path("resultingVersion").asLong(),150,id("explicit-default-return")));
            assertEquals("PENDING",reset.path("status").asText());
            var newPending=f.declaration(kind,f.plan(SELLER,root).path("planHash").asText(),id("default-still-awaiting"),"310.60");
            f.deny(f.dualHttp,SELLER,"POST",submit,newPending,409);
            var restored=f.post(f.rateHttp,MANAGER_B,f.reviewPath(reset),f.reviewBody(reset,true,id("default-return-approved")));
            assertEquals("APPROVED",restored.path("status").asText());
            // 实际 Auth 目录移动；旧审批店失效，旧归属保持，新当前店经理可在新版本正常审批。
            fx.move(BUYER,STORE_B,STORE_C);
            var stale=f.declaration(kind,f.plan(SELLER,root).path("planHash").asText(),id("old-store-approved"),"310.60");
            f.deny(f.dualHttp,SELLER,"POST",submit,stale,403);
            assertEquals(0,f.count("listing_signing_registration"));assertEquals(0,f.count("listing_commission_rate_frozen"));
            var reapproved=f.post(f.rateHttp,BUYER,f.requestPath(root,"BUYER"),f.requestBody(restored.path("resultingVersion").asLong(),190,id("new-store-up")));
            f.deny(f.rateHttp,MANAGER_B,"POST",f.reviewPath(reapproved),f.reviewBody(reapproved,true,id("old-manager")),403);
            f.post(f.rateHttp,OTHER,f.reviewPath(reapproved),f.reviewBody(reapproved,true,id("new-store-manager")));
            var plan=f.plan(SELLER,root);assertTrue(plan.path("ready").asBoolean());
            var input=f.declaration(kind,plan.path("planHash").asText(),id("new-store-final"),"310.60");
            var r=f.post(f.dualHttp,SELLER,submit,input);assertEquals(r,f.post(f.dualHttp,SELLER,submit,input));f.frozen(r,190,110,"310.60");
            var stores=f.j.queryForMap("SELECT buyer_store_org,buyer_store_business,seller_store_org,seller_store_business FROM listing_commission_terms WHERE terms_version=1");
            // 同一天有效旧店仍是冻结业绩归属，审批的新店证据不替代它。
            assertEquals(STORE_B,stores.get("buyer_store_org"));assertEquals(STORE_B_ID,stores.get("buyer_store_business"));
            assertEquals(STORE_A,stores.get("seller_store_org"));assertEquals(STORE_A_ID,stores.get("seller_store_business"));
            f.confirmComplete(r,190,110,"310.60");
            ReflectionTestUtils.invokeMethod(f.base,"testSalesEventDelivery",2);
            assertEquals(firstSellerReceipt,f.post(f.rateHttp,MANAGER_A,f.reviewPath(s),firstSellerReview));
            fx.revoke(MANAGER_A,STORE_REVIEW);
            f.deny(f.rateHttp,MANAGER_A,"POST",f.reviewPath(s),firstSellerReview,403);
            assertFalse(f.get(f.rateHttp,MANAGER_A,f.detailPath(s)).path("canReview").asBoolean());
        }
        System.out.println("SALES34_DUAL_INDEPENDENT_MANAGER_RESET_AND_REAL_DAY_STORE_MOVE_OK");
    }
    private static final String GOV="/auth/authorization/commission-rate-supervisors";
    private static MockHttpServletRequestBuilder govCall(SalesRateAuthFixture fx,long actor,String method,String path,Object data)throws Exception{
        var r=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(HttpMethod.valueOf(method),URI.create(path))
                .header("Authorization","Bearer "+fx.token(actor));
        if(data!=null)r.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(data));
        return r;
    }
    private static JsonNode govOk(MockMvc mvc,MockHttpServletRequestBuilder req)throws Exception{
        var res=mvc.perform(req).andReturn().getResponse();assertEquals(200,res.getStatus(),res.getContentAsString());
        assertEquals("no-store",res.getHeader("Cache-Control"));return JSON.readTree(res.getContentAsString());
    }
    private static JsonNode configure(SalesRateAuthFixture fx,MockMvc gov,long upper,long expected,String mode)throws Exception{
        var body=new LinkedHashMap<String,Object>();body.put("requestId",id("relation-"+mode));body.put("managerUserId",Long.toString(SELLER));body.put("expectedVersion",expected);body.put("operation",mode);body.put("reason","合成主管关系");
        if("ASSIGN".equals(mode)){body.put("supervisorUserId",Long.toString(upper));body.put("validFrom",Instant.now().minusSeconds(1).toString());body.put("validUntil",Instant.now().plusSeconds(1800).toString());}
        var pending=govOk(gov,govCall(fx,ORG_ADMIN,"POST",GOV+"/v1",body));
        assertEquals("PENDING",pending.path("status").asText());assertFalse(pending.path("effective").asBoolean());
        assertEquals(pending,govOk(gov,govCall(fx,ORG_ADMIN,"POST",GOV+"/v1",body)));return pending;
    }
    private static JsonNode activate(SalesRateAuthFixture fx,MockMvc gov,JsonNode pending)throws Exception{
        String path=GOV+"/"+pending.path("relationId").asText()+"/review/v1";
        var review=Map.of("requestId",id("governance-review"),"expectedVersion",pending.path("relationVersion").asLong(),
            "proposalHash",pending.path("proposalHash").asText(),"approved",true,"reason","合成独立复核");
        reject(gov,govCall(fx,ORG_ADMIN,"POST",path,review),403);
        var result=govOk(gov,govCall(fx,RELATION_REVIEWER,"POST",path,review));
        assertEquals(result,govOk(gov,govCall(fx,RELATION_REVIEWER,"POST",path,review)));return result;
    }
    private static void managerSupervisor(SalesRateAuthFixture fx,AuthAuthorizationRpcService auth)throws Exception{
        // 同一合成经纪人获明确经理角色能力，岗位名/管理员号均不参与授权。
        fx.grant(SELLER,STORE_READ);fx.grant(SELLER,STORE_REVIEW);
        var gov=fx.governanceHttp();
        try(var f=new Flow(fx,auth)){
            String kind="DRAFT",ref=f.draft(),root=f.rateRoot(kind,ref),submit=f.registerPath(kind,ref);
            var r=f.post(f.rateHttp,SELLER,f.requestPath(root,"BUYER"),f.requestBody(0,180,id("manager-own-fee")));
            String supervisorPath="/listings/commission-rate-reviews/"+r.path("proposalId").asText()+"/supervisor/v1";
            String supervisorReview="/listings/commission-rate-reviews/"+r.path("proposalId").asText()+"/supervisor-review/v1";
            f.deny(f.rateHttp,SELLER,"POST",f.reviewPath(r),f.reviewBody(r,true,id("manager-self-review")),403);
            f.deny(f.rateHttp,SAME_STORE_OTHER_MANAGER,"POST",f.reviewPath(r),f.reviewBody(r,true,id("manager-other-review")),403);
            f.deny(f.rateHttp,UPPER,"GET",supervisorPath,null,403);
            var pending=configure(fx,gov,UPPER,0,"ASSIGN");
            f.deny(f.rateHttp,UPPER,"GET",supervisorPath,null,403);
            var active=activate(fx,gov,pending);assertTrue(active.path("effective").asBoolean());
            assertTrue(f.get(f.rateHttp,UPPER,supervisorPath).path("canReview").asBoolean());
            f.deny(f.rateHttp,UNRELATED_UPPER,"GET",supervisorPath,null,403);
            assertEquals(1,f.get(f.rateHttp,UPPER,"/listings/commission-rate-reviews/supervisor/v1?limit=20").path("items").size());
            var upperReview=f.reviewBody(r,true,id("true-supervisor-review"));
            var approved=f.post(f.rateHttp,UPPER,supervisorReview,upperReview);
            assertEquals("APPROVED",approved.path("status").asText());
            var oldApproval=f.j.queryForMap("SELECT review_scope,supervisor_relation_id,supervisor_relation_version FROM listing_commission_rate_proposal WHERE proposal_id=?",r.path("proposalId").asText());
            assertEquals("SUPERVISOR",oldApproval.get("review_scope"));assertEquals(active.path("relationId").asText(),oldApproval.get("supervisor_relation_id"));
            assertEquals(active.path("relationVersion").asLong(),oldApproval.get("supervisor_relation_version"));
            String oldPlan=f.plan(SELLER,root).path("planHash").asText();
            var revoke=configure(fx,gov,0,active.path("relationVersion").asLong(),"REVOKE");
            var stillValid=govOk(gov,govCall(fx,ORG_ADMIN,"GET",GOV+"/"+active.path("relationId").asText()+"/v1",null));
            assertTrue(stillValid.path("effective").asBoolean());
            var revoked=activate(fx,gov,revoke);assertEquals("REVOCATION_APPLIED",revoked.path("status").asText());
            // 旧批准已无实时直属主管证明，正式登记不能沿用；原动作不删除。
            var stale=f.signHttp.perform(f.call(SELLER,"POST",submit,f.body(f.declaration(kind,oldPlan,id("revoked-relation-sign"),"320.25")))).andReturn().getResponse();
            assertTrue(Set.of(403,409).contains(stale.getStatus()),stale.getContentAsString());
            assertEquals(0,f.count("listing_signing_registration"));assertEquals(0,f.count("listing_commission_rate_frozen"));
            f.deny(f.rateHttp,UPPER,"POST",supervisorReview,upperReview,403);
            var replacement=configure(fx,gov,UNRELATED_UPPER,revoked.path("relationVersion").asLong(),"ASSIGN");
            var effective=activate(fx,gov,replacement);assertTrue(effective.path("effective").asBoolean());
            var next=f.post(f.rateHttp,SELLER,f.requestPath(root,"BUYER"),f.requestBody(approved.path("resultingVersion").asLong(),185,id("manager-new-version")));
            String nextReview="/listings/commission-rate-reviews/"+next.path("proposalId").asText()+"/supervisor-review/v1";
            f.deny(f.rateHttp,UPPER,"POST",nextReview,f.reviewBody(next,true,id("old-supervisor-late")),403);
            f.post(f.rateHttp,UNRELATED_UPPER,nextReview,f.reviewBody(next,true,id("new-direct-supervisor")));
            var good=f.declaration(kind,f.plan(SELLER,root).path("planHash").asText(),id("manager-real-supervisor-approved"),"320.25");
            var signed=f.post(f.signHttp,SELLER,submit,good);assertEquals(signed,f.post(f.signHttp,SELLER,submit,good));f.frozen(signed,185,150,"320.25");
            assertEquals(2,f.count("listing_commission_rate_proposal"));assertEquals(4,f.count("listing_commission_rate_action"));
            var history=govOk(gov,govCall(fx,ORG_ADMIN,"GET",GOV+"/v1?limit=20",null)).path("items");
            assertEquals(3,history.size());
        }
        System.out.println("SALES34_MANAGER_DIRECT_SUPERVISOR_GOVERNANCE_REVOCATION_REFREEZE_OK");
    }
    public static void main(String[] args)throws Exception{
        var fx=new SalesRateAuthFixture();
        try(var nativeAuth=new NativeAuth(fx)){
            defaults(fx,nativeAuth.auth);
            singleAdjusted(fx,nativeAuth.auth);
            dualAdjusted(fx,nativeAuth.auth);
            managerSupervisor(fx,nativeAuth.auth);
        }
        System.out.println("SALES34_NATIVE_AUTH_SIGNING_RATE_COMPLETE_AND_EVENTS_OK");
    }
}
