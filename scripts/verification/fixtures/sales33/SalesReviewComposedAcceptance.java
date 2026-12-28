package com.bkanent.business.sales;

import com.bkanent.auth.authorization.SalesReportAuthFixture;
import com.bkanent.auth.authorization.SalesReportAuthFixture.Actor;
import com.bkanent.business.sales.security.SalesReportAccessClient;
import com.bkanent.business.config.AnalyticsAuthorizationProperties;
import com.bkanent.business.security.BusinessAuthorizationIngressFilter;
import com.bkanent.businessreview.domain.*;
import com.bkanent.businessreview.persistence.*;
import com.bkanent.businessreview.security.*;
import com.bkanent.businessreview.service.ReviewApplicationService;
import com.bkanent.businessreview.web.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingSalesFactsRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.service.SalesReportListingFixture;
import com.fasterxml.jackson.databind.*;
import org.apache.dubbo.config.ApplicationConfig;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.interceptor.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.net.*;
import java.time.*;
import java.security.*;
import java.util.*;
import static com.bkanent.listing.service.SalesReportListingFixture.*;
import static com.bkanent.businessreview.service.ReviewApplicationService.*;
import static com.bkanent.common.authz.SalesReportScopeReceipt.STORE;
import static org.junit.jupiter.api.Assertions.*;

public final class SalesReviewComposedAcceptance {
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    private static final String BASE="/platform-operations/reviews",REPORT="/platform-operations/analytics/sales-reports/v1/months/2026-10?scope=STORE",PLATFORM="platform-operations-service";
    private static final long MANAGER=113, OWNER2=117, NONELIGIBLE=118, OUTSIDE=119;
    private static long epoch(String value){return Instant.parse(value).toEpochMilli();}
    private static int port()throws Exception{try(var socket=new ServerSocket(0,1,InetAddress.getByName("::1"))){return socket.getLocalPort();}}
    private static void migration(JdbcTemplate jdbc,String file)throws Exception{
        String ddl=Files.readString(Path.of("../sql/migrations/"+file+".sql")).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
            .replaceAll(" ENGINE=InnoDB[^;]*","").replaceAll(" ON UPDATE CURRENT_TIMESTAMP\\(6\\)","");
        for(String statement:ddl.split(";(?=\\n|$)"))if(!statement.isBlank())jdbc.execute(statement);
    }
    @SuppressWarnings("unchecked")
    private static <T>T transactional(T target,DataSourceTransactionManager manager){
        var pf=new ProxyFactory(target);pf.setProxyTargetClass(true);
        pf.addAdvice(new TransactionInterceptor(manager,new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        return (T)pf.getProxy();
    }
    private static final class Http{
        final MockMvc mvc;final AuthAuthorizationRpcService auth;final SalesReportAuthFixture fx;final KeyPair gateway;
        Http(MockMvc mvc,AuthAuthorizationRpcService auth,SalesReportAuthFixture fx,KeyPair gateway){this.mvc=mvc;this.auth=auth;this.fx=fx;this.gateway=gateway;}
        JsonNode call(long actor,String method,String path,Object data,int expected)throws Exception{
            var body=data==null?"":JSON.writeValueAsString(data);
            var result=mvc.perform(SalesReportComposedAcceptance.signed(auth,fx,gateway,actor,PLATFORM,method,path,body)).andReturn().getResponse();
            assertEquals(expected,result.getStatus(),result.getContentAsString());
            var parsed=JSON.readTree(result.getContentAsString());
            if(expected==200)assertTrue(parsed.path("success").asBoolean(),parsed.toString());
            else assertFalse(parsed.path("success").asBoolean(),parsed.toString());
            return expected==200?parsed.path("data"):parsed;
        }
        JsonNode get(long actor,String path)throws Exception{return call(actor,"GET",path,null,200);}
        JsonNode post(long actor,String path,Object body)throws Exception{return call(actor,"POST",path,body,200);}
    }
    public static void main(String[] args)throws Exception{
        var kpg=KeyPairGenerator.getInstance("Ed25519");var gateway=kpg.generateKeyPair();var platform=kpg.generateKeyPair();var review=kpg.generateKeyPair();
        var managerRole=List.of(STORE,CREATE,READ,PLAN_WRITE,PLAN_CONFIRM,OBSERVATION_READ);
        var actionRole=List.of(ACTION_READ_OWN,ACTION_FEEDBACK_OWN);
        var fx=new SalesReportAuthFixture(gateway,platform,review,List.of(
            new Actor(BUYER,BUYER_BROKER,COMPANY,STORE_A,BUSINESS_A,actionRole),
            new Actor(SELLER,SELLER_BROKER,COMPANY,STORE_B,BUSINESS_B,actionRole),
            new Actor(MANAGER,null,COMPANY,STORE_A,BUSINESS_A,managerRole),
            new Actor(OWNER2,217L,COMPANY,STORE_A,BUSINESS_A,actionRole),
            new Actor(NONELIGIBLE,218L,COMPANY,STORE_A,BUSINESS_A,List.of(ACTION_READ_OWN)),
            new Actor(OUTSIDE,219L,COMPANY,STORE_B,BUSINESS_B,managerRole)));
        var app=new ApplicationConfig("sales33-composed-isolated");app.setQosEnable(false);app.setEnableFileCache(false);app.setMetadataServicePort(port());
        try(var listing=new SalesReportListingFixture(fx.authority,platform);
            var ar=new SalesReportComposedAcceptance.Native<>(app,AuthAuthorizationRpcService.class,fx.provider,"authorization");
            var lr=new SalesReportComposedAcceptance.Native<>(app,ListingSalesFactsRpcService.class,listing.provider,"sales-facts")){
            var auth=ar.proxy;
            listing.seed(4,true,true,true,"700.00",epoch("2026-09-30T16:10:00Z"),epoch("2026-10-02T04:00:00Z"),epoch("2026-10-31T16:10:00Z"));
            var ds=new DriverManagerDataSource("jdbc:h2:mem:sales33-platform-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
            var j=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);
            SalesReportComposedAcceptance.installPlatformReportSchema(j);JdbcReviewRepositoryTest.createTables(j);
            var reportAccess=new SalesReportAccessClient(auth::checkSalesReportScope,lr.proxy::read,lr.proxy::refreshRegistered,"platform-sales-report-current",platform.getPrivate(),
                Map.of("sales32-auth",fx.authority.getPublic()),Map.of("sales32-listing",listing.keys.getPublic()),Clock.systemUTC());
            var reports=new SalesReportRepository(j,JSON,tm);
            var reportProps=new AnalyticsAuthorizationProperties();reportProps.setEnabled(true);reportProps.setAuthorityPublicKeys(Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(fx.authority.getPublic())));
            var reportHttp=new Http(MockMvcBuilders.standaloneSetup(new SalesReportController(new SalesReportService(reportAccess,reports)))
                .setControllerAdvice(new SalesReportExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(new BusinessAuthorizationIngressFilter(reportProps)).build(),auth,fx,gateway);
            var report=reportHttp.get(MANAGER,REPORT);
            var repo=transactional(new JdbcReviewRepository(j,JSON),tm);
            var assignees=new ReviewAssigneeAccessClient(auth::checkReviewAssigneeScope,"platform-review-assignees-current",review.getPrivate(),Map.of("sales32-auth",fx.authority.getPublic()),Clock.systemUTC());
            var service=transactional(new ReviewApplicationService(repo,new FormalReviewSource(reports),new VerifiedStoreScopeAdapter(),assignees,new ObservationCalculator(),JSON),tm);
            var props=new BusinessReviewAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(fx.authority.getPublic())));
            var http=new Http(MockMvcBuilders.standaloneSetup(new ReviewController(service)).setControllerAdvice(new ReviewExceptionHandler(),new AuthzRestExceptionHandler())
                .addFilters(new BusinessReviewAuthorizationIngressFilter(props)).build(),auth,fx,gateway);
            var create=Map.of("storeId",BUSINESS_A,"month","2026-10","reportId",report.path("reportId").asText(),"reportVersion",report.path("version").asLong(),"requestId","review-create-1");
            var matter=http.post(MANAGER,BASE,create);
            assertEquals(matter,http.post(MANAGER,BASE,create));
            String path=BASE+"/"+matter.path("reviewId").asText();
            assertEquals("REAL",matter.path("dataMode").asText());
            assertEquals("NOT_CONNECTED",matter.at("/evidence/0/attributes/directViewingSource").asText());
            assertEquals("NOT_CONNECTED",matter.at("/evidence/0/attributes/directInterviewSource").asText());
            var obs=http.get(MANAGER,path+"/observations");assertEquals("UNKNOWN",obs.at("/efficiency/status").asText());assertTrue(obs.at("/efficiency/value").isNull());
            http.call(OUTSIDE,"GET",path,null,403);http.call(BUYER,"GET",path,null,403);http.call(OUTSIDE,"POST",BASE,create,403);
            var candidates=http.get(MANAGER,BASE+"/assignees").path("items");var candidateIds=new HashSet<Long>();
            candidates.forEach(row->candidateIds.add(row.path("actorId").asLong()));
            assertEquals(Set.of(BUYER,OWNER2),candidateIds);
            var diag=http.get(MANAGER,path+"/diagnosis-version");
            var actions=List.of(Map.of("description","补充需求记录","ownerActorId",BUYER,"dueAt",Instant.now().plusSeconds(3600).toString()),
                Map.of("description","核对服务流程","ownerActorId",OWNER2,"dueAt",Instant.now().plusSeconds(7200).toString()));
            var invalid=Map.of("expectedMatterVersion",diag.path("matterVersion").asLong(),"expectedDiagnosisRevision",diag.path("diagnosisRevision").asInt(),"requestId","invalid-assignee",
                "actions",List.of(Map.of("description","非法指派","ownerActorId",NONELIGIBLE,"dueAt",Instant.now().plusSeconds(3600).toString())));
            http.call(MANAGER,"POST",path+"/plans",invalid,403);
            var planBody=Map.of("expectedMatterVersion",diag.path("matterVersion").asLong(),"expectedDiagnosisRevision",diag.path("diagnosisRevision").asInt(),
                "requestId","plan1","actions",actions);
            var plan=http.post(MANAGER,path+"/plans",planBody);assertEquals(plan,http.post(MANAGER,path+"/plans",planBody));
            assertEquals(MANAGER,plan.path("createdByActorId").asLong());
            var confirm=Map.of("expectedPlanVersion",plan.path("version").asInt(),"parameterHash",plan.path("parameterHash").asText(),"requestId","confirm1");
            var confirmed=http.post(MANAGER,path+"/plans/confirm",confirm);assertEquals(confirmed,http.post(MANAGER,path+"/plans/confirm",confirm));
            assertEquals(2,confirmed.path("actions").size());var a=http.get(BUYER,BASE+"/actions/mine").path("items");var b=http.get(OWNER2,BASE+"/actions/mine").path("items");
            assertEquals(1,a.size());assertEquals(1,b.size());assertEquals(BUYER,a.get(0).path("ownerActorId").asLong());assertEquals(OWNER2,b.get(0).path("ownerActorId").asLong());
            String actionPath=path+"/actions/"+a.get(0).path("actionId").asText()+"/feedback";
            var feedback=Map.of("requestId","feedback1","expectedActionVersion",a.get(0).path("version").asLong(),"status","IN_PROGRESS","evidenceLevel","USER_REPORTED","note","本人如实记录");
            http.call(MANAGER,"POST",actionPath,feedback,403);http.call(OWNER2,"POST",actionPath,feedback,403);
            var receipt=http.post(BUYER,actionPath,feedback);assertEquals(receipt,http.post(BUYER,actionPath,feedback));
            fx.revoke(BUYER,ACTION_FEEDBACK_OWN);http.call(BUYER,"POST",actionPath,feedback,403);
            listing.seed(7,false,true,true,"200.00",epoch("2026-10-05T09:00:00Z"),epoch("2026-10-05T10:00:00Z"),0);
            var newer=reportHttp.get(MANAGER,REPORT);assertTrue(newer.path("version").asLong()>report.path("version").asLong());
            var pending=http.get(MANAGER,path);
            assertEquals("PLAN_PENDING_REVIEW",pending.path("status").asText());
            http.call(MANAGER,"GET",path+"/diagnosis-version",null,409);
            var refresh=Map.of("expectedMatterVersion",pending.path("version").asLong(),"reportId",newer.path("reportId").asText(),
                "reportVersion",newer.path("version").asLong(),"requestId","review-source-refresh");
            http.call(OWNER2,"POST",path+"/refresh",refresh,403);
            var renewed=http.post(MANAGER,path+"/refresh",refresh);
            assertEquals(renewed,http.post(MANAGER,path+"/refresh",refresh));
            assertEquals(matter.path("reviewId").asText(),renewed.path("reviewId").asText());
            assertEquals(newer.path("reportId").asText(),renewed.path("reportId").asText());
            assertEquals(2,http.get(MANAGER,path+"/diagnoses").size());
            assertEquals(report.path("reportId").asText(),http.get(MANAGER,path+"/diagnoses").at("/1/evidence/0/source/sourceId").asText());
            assertEquals(2,http.get(MANAGER,path+"/diagnosis-version").path("diagnosisRevision").asInt());
            assertEquals("PLAN_PENDING_REVIEW",http.post(MANAGER,BASE,create).path("status").asText());
            assertEquals("OPEN",http.get(MANAGER,path).path("status").asText());
            assertEquals(2,http.get(MANAGER,path+"/actions").size());
            assertEquals(receipt.path("version").asLong(),http.get(MANAGER,path+"/actions").findValues("version").stream()
                .mapToLong(JsonNode::asLong).max().orElseThrow());
            fx.revoke(MANAGER,READ);http.call(MANAGER,"GET",path,null,403);
            assertEquals(1,j.queryForObject("SELECT COUNT(*) FROM store_review_matter",Integer.class));
            assertEquals(2,j.queryForObject("SELECT COUNT(*) FROM store_review_action",Integer.class));
            System.out.println("SALES33_NATIVE_AUTH_LISTING_PLATFORM_REVIEW_OWNER_AND_SOURCE_VERSION_OK");
        }finally{org.apache.dubbo.rpc.model.FrameworkModel.defaultModel().destroy();}
    }
}
