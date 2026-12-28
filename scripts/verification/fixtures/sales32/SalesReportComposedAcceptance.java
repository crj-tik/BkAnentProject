package com.bkanent.business.sales;

import com.bkanent.auth.authorization.SalesReportAuthFixture;
import com.bkanent.auth.authorization.SalesReportAuthFixture.Actor;
import com.bkanent.business.sales.security.SalesReportAccessClient;
import com.bkanent.business.sales.security.SalesReportAccess;
import com.bkanent.common.sales.SalesReportFacts;
import com.bkanent.business.config.AnalyticsAuthorizationProperties;
import com.bkanent.business.security.BusinessAuthorizationIngressFilter;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingSalesFactsRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.service.SalesReportListingFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static com.bkanent.listing.service.SalesReportListingFixture.*;
import static com.bkanent.common.authz.SalesReportScopeReceipt.*;
import static org.junit.jupiter.api.Assertions.*;

/** 三个独立授权签名根、真实 Auth 与 Listing 环回 RPC、真实 Platform HTTP 入口和独立 H2。 */
public final class SalesReportComposedAcceptance {
    private static final String BASE="/platform-operations/analytics/sales-reports/v1";
    private static final String PLATFORM="platform-operations-service",LISTING="listing-master-service";
    private static final String SIGN="2026-10",COMP="2026-11";
    private static final long MANAGER=113,ADMIN=115,OUTSIDE=119,NONBROKER=117;
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    private static long epoch(String value){return Instant.parse(value).toEpochMilli();}
    private static String nonce(){var bytes=new byte[32];new SecureRandom().nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    static MockHttpServletRequestBuilder signed(AuthAuthorizationRpcService auth,SalesReportAuthFixture fx,KeyPair gateway,
            long actor,String audience,String method,String path,String content){
        URI uri=URI.create(path);String token=fx.token(actor);byte[] body=content.getBytes(StandardCharsets.UTF_8);
        long now=Instant.now().getEpochSecond();String hash=AuthzCanonicalHash.bodyHash(body);
        var b=new RequestBinding("gateway",audience,method,uri.getPath(),uri.getPath(),AuthzWireCodec.parseQuery(uri.getRawQuery()),
            UUID.randomUUID().toString(),null,null,hash,hash,nonce(),now,now+60);
        var p=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,b.requestId(),
                AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+60,AuthzContract.ALGORITHM,"sales32-gateway",null),gateway.getPrivate());
        var a=auth.resolveRequestAuthorization(token,b,p);
        var builder=request(HttpMethod.valueOf(method),uri).header("Authorization","Bearer "+token)
            .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
            .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(a));
        if(body.length!=0)builder.contentType(MediaType.APPLICATION_JSON).content(body);
        return builder;
    }
    private static JsonNode ok(MockMvc http,MockHttpServletRequestBuilder request)throws Exception{
        var response=http.perform(request).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());var result=JSON.readTree(response.getContentAsString());
        assertTrue(result.path("success").asBoolean(),result.toString());return result.path("data");
    }
    private static String month(String month,String scope){return BASE+"/months/"+month+"?scope="+scope;}
    private static void metrics(JsonNode report,Long signed,String price,Long completed,String commission){
        var data=report.path("metrics");if(signed==null)assertTrue(data.path("signedCount").isNull(),data.toString());else assertEquals(signed.longValue(),data.path("signedCount").asLong());
        if(price==null)assertTrue(data.path("signedAmountYuan").isNull(),data.toString());else assertEquals(0,new BigDecimal(price).compareTo(new BigDecimal(data.path("signedAmountYuan").asText())));
        if(completed==null)assertTrue(data.path("completedCount").isNull(),data.toString());else assertEquals(completed.longValue(),data.path("completedCount").asLong());
        if(commission==null)assertTrue(data.path("confirmedCommissionYuan").isNull(),data.toString());else assertEquals(0,new BigDecimal(commission).compareTo(new BigDecimal(data.path("confirmedCommissionYuan").asText())));
    }
    private static JsonNode change(JsonNode report,String deal){
        for(JsonNode c:report.path("changeRefs"))if(c.path("dealRef").asText().equals(deal))return c;
        throw new AssertionError("缺少确切交易变更来源: "+report);
    }
    private record Registered(String key,String ref,String sourceKey,long version){}
    private static Registered registered(JdbcTemplate jdbc,String month,String scope,long ref){
        var rows=jdbc.query("""
            SELECT h.scope_key,r.projection_ref,r.projection_scope_key,h.latest_version FROM business_sales_report_head h
             JOIN business_sales_report_refresh r ON r.scope_key=h.scope_key
            WHERE h.business_month=? AND h.scope_kind=? AND h.scope_ref=?
            """,(rs,n)->new Registered(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4)),month,scope,ref);
        assertEquals(1,rows.size());return rows.get(0);
    }
    private static JsonNode stored(JdbcTemplate jdbc,Registered registration)throws Exception{
        return JSON.readTree(jdbc.queryForObject("""
             SELECT v.report_json FROM business_sales_report_head h JOIN business_sales_report_version v
               ON v.scope_key=h.scope_key AND v.version_no=h.latest_version WHERE h.scope_key=?
            """,String.class,registration.key()));
    }
    private static void due(JdbcTemplate jdbc,Registered registration){
        // 仅隔离H2将真实已登记时钟置为到期，不调用 refreshDue，也不用用户 GET 触发。
        assertEquals(1,jdbc.update("UPDATE business_sales_report_refresh SET next_refresh_ms=0 WHERE scope_key=? AND lease_token IS NULL",registration.key()));
    }
    private static JsonNode waitRefresh(JdbcTemplate jdbc,Registered registration,String expected)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        for(;;){
            var state=jdbc.queryForObject("SELECT last_check_state FROM business_sales_report_refresh WHERE scope_key=?",String.class,registration.key());
            var finished=jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_refresh WHERE scope_key=? AND next_refresh_ms>0 AND lease_token IS NULL",Integer.class,registration.key());
            if(expected.equals(state)&&finished==1)return stored(jdbc,registration);
            if(System.nanoTime()>until)throw new AssertionError("后台真实定时器未完成 "+expected+" 最新状态 "+state);
            Thread.sleep(30);
        }
    }
    private static JsonNode background(JdbcTemplate jdbc,Registered registration)throws Exception{
        due(jdbc,registration);return waitRefresh(jdbc,registration,"SUCCEEDED");
    }
    private static final class BackgroundPause {
        final String ref;volatile long expires;final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        BackgroundPause(String ref){this.ref=ref;}
    }
    private static SalesReportAccess withControlledRace(SalesReportAccess actual,AtomicReference<BackgroundPause> gate){
        return new SalesReportAccess(){
            @Override public SalesReportScopeReceipt authorize(String month,Scope scope){return actual.authorize(month,scope);}
            @Override public SalesReportFacts.Reply read(SalesReportScopeReceipt scope){return actual.read(scope);}
            @Override public RegisteredRead readRegistered(String ref,String scopeKey,String month){
                // 控制真实消息返回顺序，不伪造授权、事实、时间或来源签名。
                var answer=actual.readRegistered(ref,scopeKey,month);
                var pausing=gate.get();
                if(pausing!=null&&pausing.ref.equals(ref)&&gate.compareAndSet(pausing,null)){
                    pausing.expires=answer.expiresAtEpochSecond();pausing.entered.countDown();
                    try{if(!pausing.release.await(4,TimeUnit.SECONDS))throw new IllegalStateException("真实返回竞态试验超时");}
                    catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new IllegalStateException(stopped);}
                }
                return answer;
            }
        };
    }
    private static AnnotationConfigApplicationContext scheduler(SalesReportAccess source,SalesReportRepository repository){
        var c=new AnnotationConfigApplicationContext();
        c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("sales32-isolated-clock",Map.of(
            "platform-operations.sales.enabled","true","platform-operations.sales.refresh-delay-ms","100")));
        c.register(SalesReportSchedulingConfiguration.class);
        c.registerBean(SalesReportRefreshWorker.class,()->new SalesReportRefreshWorker(source,repository));
        c.refresh();return c;
    }
    private static CallerProof projectionProof(KeyPair platform,String ref,long issue,long expiry){
        return AuthzSignature.sign(new CallerProof(PLATFORM,LISTING,AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION,UUID.randomUUID().toString(),
            SalesReportFacts.projectionRequestHash(ref),nonce(),issue,expiry,AuthzContract.ALGORITHM,"platform-sales-report-current",null),platform.getPrivate());
    }
    private static int port()throws Exception{try(var s=new ServerSocket(0,1,InetAddress.getByName("::1"))){return s.getLocalPort();}}
    /** 禁止 in-JVM 捷径或注册真实外部服务；核验实际 provider 导出地址仅环回。 */
    private static final class Native<T> implements AutoCloseable{
        private final ServiceConfig<T> service;
        private final ReferenceConfig<T> reference;
        final T proxy;
        Native(ApplicationConfig app,Class<T> type,T provider,String group)throws Exception{
            int port=port();var protocol=new ProtocolConfig("dubbo",port);
            service=new ServiceConfig<>();service.setApplication(app);service.setRegistry(new RegistryConfig("N/A"));
            service.setRegister(false);service.setProtocol(protocol);service.setScope("remote");service.setGroup(group);service.setVersion("1.0");
            service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");service.setInterface(type);service.setRef(provider);service.export();
            var url=service.getExportedUrls().stream().filter(u->"dubbo".equals(u.getProtocol())).findFirst().orElseThrow();
            if(!InetAddress.getByName(url.getHost()).isLoopbackAddress()||!InetAddress.getByName(url.getParameter("bind.ip")).isLoopbackAddress())throw new IllegalStateException("native provider not isolated");
            reference=new ReferenceConfig<>();reference.setApplication(app);reference.setRegistry(new RegistryConfig("N/A"));
            reference.setInterface(type);reference.setGroup(group);reference.setVersion("1.0");reference.setInjvm(false);reference.setScope("remote");
            reference.setRetries(0);reference.setTimeout(2500);reference.setCheck(true);reference.setParameters(Map.of("serialization","fastjson2ctor"));
            reference.setUrl("dubbo://[::1]:"+port+"/"+type.getName());proxy=reference.get();
        }
        @Override public void close(){reference.destroy();service.unexport();}
    }
    public static void main(String[] args)throws Exception {
        var kpg=KeyPairGenerator.getInstance("Ed25519");var gateway=kpg.generateKeyPair();var platform=kpg.generateKeyPair();
        var authFixture=new SalesReportAuthFixture(gateway,platform,List.of(
            new Actor(BUYER,BUYER_BROKER,COMPANY,STORE_A,BUSINESS_A,List.of(OWN,RANK,"listing.commission.read.own","listing.commission.confirm.own")),
            new Actor(SELLER,SELLER_BROKER,COMPANY,STORE_B,BUSINESS_B,List.of(OWN,RANK,"listing.commission.read.own","listing.commission.confirm.own")),
            new Actor(MANAGER,null,COMPANY,STORE_A,BUSINESS_A,List.of(STORE,RANK)),
            new Actor(ADMIN,null,COMPANY,STORE_C,BUSINESS_C,List.of(ALL)),
            new Actor(NONBROKER,null,COMPANY,STORE_A,BUSINESS_A,List.of(RANK)),
            new Actor(OUTSIDE,333L,60,987,1987,List.of(OWN,RANK))
        ));
        var app=new ApplicationConfig("sales32-composed-isolated");app.setQosEnable(false);app.setEnableFileCache(false);app.setMetadataServicePort(port());
        try(var listing=new SalesReportListingFixture(authFixture.authority,platform);
            var ar=new Native<>(app,AuthAuthorizationRpcService.class,authFixture.provider,"authorization");
            var lr=new Native<>(app,ListingSalesFactsRpcService.class,listing.provider,"sales-facts")){
            var auth=ar.proxy;
            var d1=listing.seed(4,true,true,true,"700.00",epoch("2026-09-30T16:10:00Z"),epoch("2026-10-02T04:00:00Z"),epoch("2026-10-31T16:10:00Z"));
            var d2=listing.seed(5,false,true,false,"300.00",epoch("2026-10-03T09:00:00Z"),epoch("2026-10-03T10:00:00Z"),0);
            var ds=new DriverManagerDataSource("jdbc:h2:mem:platform-sales32-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
            var jdbc=new JdbcTemplate(ds);
            for(String ddl:Files.readString(Path.of("../sql/migrations/20261228_platform_sales_report_versions.sql")).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ENGINE=InnoDB[^;]*","").split(";(?=\\n|$)"))if(!ddl.isBlank())jdbc.execute(ddl);
            var access=new SalesReportAccessClient(auth::checkSalesReportScope,lr.proxy::read,lr.proxy::refreshRegistered,"platform-sales-report-current",platform.getPrivate(),
                    Map.of("sales32-auth",authFixture.authority.getPublic()),Map.of("sales32-listing",listing.keys.getPublic()),Clock.systemUTC());
            var repository=new SalesReportRepository(jdbc,JSON,new DataSourceTransactionManager(ds));
            var gate=new AtomicReference<BackgroundPause>();
            var backgroundAccess=withControlledRace(access,gate);
            var service=new SalesReportService(access,repository);
            var props=new AnalyticsAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(authFixture.authority.getPublic())));
            var http=MockMvcBuilders.standaloneSetup(new SalesReportController(service))
                .setControllerAdvice(new SalesReportExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(new BusinessAuthorizationIngressFilter(props)).build();
            var october=ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(SIGN,"COMPANY"),""));
            var november=ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(COMP,"COMPANY"),""));
            metrics(october,2L,"1000",0L,"0");metrics(november,0L,"0",1L,"0");
            var both=ok(http,signed(auth,authFixture,gateway,BUYER,PLATFORM,"GET",month(SIGN,"PERSONAL"),""));
            metrics(both,1L,"700",0L,"0");assertEquals(1,both.at("/currentStoreMetrics/signedCount").asLong());
            metrics(ok(http,signed(auth,authFixture,gateway,MANAGER,PLATFORM,"GET",month(SIGN,"STORE"),"")),1L,"700",0L,"0");
            String rank=BASE+"/rankings?month="+SIGN+"&metric=SIGNED_COUNT&limit=25";
            var ranks=ok(http,signed(auth,authFixture,gateway,MANAGER,PLATFORM,"GET",rank,""));
            assertEquals(1,ranks.path("items").size());assertEquals(Long.toString(BUYER),ranks.at("/items/0/employeeRef").asText());
            var on=registered(jdbc,SIGN,"COMPANY",COMPANY);var cn=registered(jdbc,COMP,"COMPANY",COMPANY);
            try(var scheduled=scheduler(backgroundAccess,repository)){
            // 已注册的原月真实定时器自动处理新增正式登记和随后完成；中途没有用户GET。
            var d3=listing.seed(7,false,true,false,"200.00",epoch("2026-10-05T09:00:00Z"),epoch("2026-10-05T10:00:00Z"),0);
            var registeredSigning=background(jdbc,on);metrics(registeredSigning,3L,"1200",0L,"0");
            assertTrue(registeredSigning.path("version").asLong()>october.path("version").asLong());
            assertEquals(november,background(jdbc,cn)); // 新签约不是新完成
            listing.completeExisting(d3,epoch("2026-11-02T09:00:00Z"));
            var registeredCompletion=background(jdbc,cn);metrics(registeredCompletion,0L,"0",2L,"0");
            assertTrue(registeredCompletion.path("version").asLong()>november.path("version").asLong());
            assertEquals(registeredCompletion,background(jdbc,cn)); // 同水位真实后台重试不增版
            assertEquals(registeredSigning,background(jdbc,on)); // 次月完成不改变签约月版次

            // Auth 真实调店：旧分类后台在RPC已返回时停住；当前用户重新获权后新分类优先。
            var personalOld=registered(jdbc,SIGN,"PERSONAL",BUYER);
            var pause=new BackgroundPause(personalOld.ref());gate.set(pause);due(jdbc,personalOld);
            try{
                assertTrue(pause.entered.await(10,TimeUnit.SECONDS),"未等到真实旧投影后台回执");
                authFixture.changeStore(BUYER,STORE_C);

                var moved=ok(http,signed(auth,authFixture,gateway,BUYER,PLATFORM,"GET",month(SIGN,"PERSONAL"),""));
                metrics(moved,1L,"700",0L,"0");assertEquals(0,moved.at("/currentStoreMetrics/signedCount").asLong());assertEquals(1,moved.at("/otherStoreMetrics/signedCount").asLong());
                var personalNew=registered(jdbc,SIGN,"PERSONAL",BUYER);assertNotEquals(personalOld.ref(),personalNew.ref());
                assertTrue(Instant.now().getEpochSecond()<pause.expires,"竞态必须使用未失效的旧真实短证明");
                pause.release.countDown();
                // 后到的旧分类不能覆盖新现态；随后真实新投影自动重查也不应凭空多一个版本。
                assertEquals(moved,background(jdbc,personalNew));
            }finally{pause.release.countDown();}
            assertEquals(0,ok(http,signed(auth,authFixture,gateway,MANAGER,PLATFORM,"GET",rank,"")).path("items").size());
            // 真实佣金确认HTTP使用新店实际身份；原完成月份才出现佣金。
            String fee="/listings/commissions/"+d1.buyerFee()+"/confirm/v1";
            String body=JSON.writeValueAsString(Map.of("requestId","native-confirm-buyer","expectedVersion",1,"commissionDataHash",listing.feeHash(d1.buyerFee()),"confirmDecision",true));
            var confirmed=ok(listing.feeHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"POST",fee,body));
            var updated=background(jdbc,cn);
            metrics(updated,0L,"0",2L,"10.50");assertTrue(updated.path("version").asLong()>registeredCompletion.path("version").asLong());
            var ref=change(updated,d1.signing()).at("/confirmedCommissionRefs/0");
            assertEquals(d1.buyerFee().toString(),ref.path("commissionId").asText());assertEquals("BUYER",ref.path("feeSide").asText());
            assertEquals(confirmed.path("decisionId").asText(),ref.path("confirmationRef").asText());assertEquals(confirmed.path("resultingVersion").asLong(),ref.path("version").asLong());
            assertEquals(d1.completion(),change(updated,d1.signing()).path("completionRef").asText());
            assertEquals(registeredSigning,background(jdbc,on)); // 佣金确认不改变签约月版本
            String actualConfirmationMonth=YearMonth.from(Instant.parse(confirmed.path("decidedAt").asText()).atZone(ZoneId.of("Asia/Shanghai"))).toString();
            assertNotEquals(COMP,actualConfirmationMonth);
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM business_sales_report_head WHERE business_month=?",Integer.class,actualConfirmationMonth));
            metrics(ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(actualConfirmationMonth,"COMPANY"),"")),0L,"0",0L,"0");
            String cancellation=listing.cancel(d2,epoch("2026-12-02T08:00:00Z"));
            var cancelled=background(jdbc,on);metrics(cancelled,2L,"900",0L,"0");assertEquals("CANCELLED",change(cancelled,d2.signing()).path("endKind").asText());assertEquals(cancellation,change(cancelled,d2.signing()).path("endRef").asText());
            String proposal=listing.proposeVoid(d1,epoch("2026-12-03T08:00:00Z"));
            assertEquals(cancelled,background(jdbc,on));assertEquals(updated,background(jdbc,cn)); // 提案不影响原月指标及版次
            String voidDecision=listing.confirmVoid(d1,proposal,epoch("2026-12-03T08:01:00Z"));
            var voided=background(jdbc,cn);metrics(voided,0L,"0",1L,"10.50");assertEquals("VOIDED",change(voided,d1.signing()).path("endKind").asText());assertEquals(voidDecision,change(voided,d1.signing()).path("endRef").asText());assertEquals(ref,change(voided,d1.signing()).at("/confirmedCommissionRefs/0"));
            var voidedSigning=background(jdbc,on);metrics(voidedSigning,1L,"200",0L,"0");
            assertEquals(voidDecision,change(voidedSigning,d1.signing()).path("endRef").asText());
            assertEquals(voided,background(jdbc,cn));

            // 使用真实服务验证错误绑定/过期短证明；无权新建投影、不能借旧期的引用扩新范围。
            var latestProjection=registered(jdbc,COMP,"COMPANY",COMPANY);int projections=listing.projectionCount();long now=Instant.now().getEpochSecond();
            var wrongProof=projectionProof(platform,latestProjection.ref(),now,now+5);
            var expiredProof=projectionProof(platform,latestProjection.ref(),now-12,now-7);
            assertThrows(RuntimeException.class,()->lr.proxy.refreshRegistered(UUID.randomUUID().toString(),wrongProof));
            assertThrows(RuntimeException.class,()->lr.proxy.refreshRegistered(latestProjection.ref(),expiredProof));
            assertEquals(projections,listing.projectionCount());
            // 本域注册引用异常时，定时器失败并保留旧报告；既不写假零，也不扩散查询。
            String forged=UUID.randomUUID().toString();
            assertEquals(1,jdbc.update("UPDATE business_sales_report_refresh SET projection_ref=? WHERE scope_key=? AND lease_token IS NULL",forged,latestProjection.key()));
            due(jdbc,latestProjection);
            assertEquals(voided,waitRefresh(jdbc,latestProjection,"SOURCE_UNAVAILABLE"));
            assertEquals(1,jdbc.update("UPDATE business_sales_report_refresh SET projection_ref=? WHERE scope_key=? AND lease_token IS NULL",latestProjection.ref(),latestProjection.key()));
            assertEquals(voided,background(jdbc,latestProjection));assertEquals(projections,listing.projectionCount());
            // 原签约/完成月历史版本不可改，当前权限撤销后即使用尚未到期的旧Gateway票据也拒绝。
            String oldOct=BASE+"/months/"+SIGN+"/versions/"+october.path("version").asLong()+"?scope=COMPANY";
            assertEquals(october,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",oldOct,"")));
            String oldNov=BASE+"/months/"+COMP+"/versions/"+november.path("version").asLong()+"?scope=COMPANY";
            assertEquals(november,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",oldNov,"")));
            var stale=signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",oldOct,"");
            authFixture.revoke(ADMIN,ALL);
            assertTrue(http.perform(stale).andReturn().getResponse().getStatus()>=400);
            // 后台只复核已注册原期，用户读取仍执行新Auth；撤权不能把服务短证明变为用户可读凭证。
            assertEquals(voided,background(jdbc,cn));
            // 旧未知归属只在获权本店报告公开来源缺口，不猜到其他门店、不当作0。
            listing.seed(6,false,false,true,"99.00",epoch("2026-09-30T16:20:00Z"),epoch("2026-10-02T05:00:00Z"),0);
            var unknown=ok(http,signed(auth,authFixture,gateway,MANAGER,PLATFORM,"GET",month(SIGN,"STORE"),""));
            assertTrue(unknown.at("/metrics/signedCount").isNull(),unknown.toString());
            var foreign=ok(http,signed(auth,authFixture,gateway,OUTSIDE,PLATFORM,"GET",month(SIGN,"PERSONAL"),""));metrics(foreign,0L,"0",0L,"0");
            System.out.println("SALES32_REGISTERED_NATIVE_SCHEDULED_ORIGINAL_MONTH_REFRESH_RACE_AND_DENIAL_OK");
            }
            System.out.println("SALES32_NATIVE_AUTH_LISTING_PLATFORM_SIGNED_MONTH_REPORT_SCOPE_VERSIONS_RANK_OK");
        } finally {org.apache.dubbo.rpc.model.ApplicationModel.defaultModel().destroy();}
    }
}
