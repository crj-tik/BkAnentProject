package com.bkanent.business.sales;

import com.bkanent.auth.authorization.SalesReportAuthFixture;
import com.bkanent.auth.authorization.SalesReportAuthFixture.Actor;
import com.bkanent.business.config.AnalyticsAuthorizationProperties;
import com.bkanent.business.security.BusinessAuthorizationIngressFilter;
import com.bkanent.business.sales.security.SalesReportAccessClient;
import com.bkanent.businessreview.domain.*;
import com.bkanent.businessreview.persistence.*;
import com.bkanent.businessreview.security.*;
import com.bkanent.businessreview.service.*;
import com.bkanent.businessreview.web.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.sales.ReviewListingSourceFacts;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.service.SalesReportListingFixture;
import com.fasterxml.jackson.databind.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static com.bkanent.listing.service.SalesReportListingFixture.*;
import static com.bkanent.businessreview.service.ReviewApplicationService.*;
import static com.bkanent.common.authz.SalesReportScopeReceipt.STORE;
import static org.junit.jupiter.api.Assertions.*;

/** 真签入/当前Auth/实际Listing结算事实查询/原平台月报及源核验HTTP；合成隔离H2，退款确认用既有外部模拟。 */
public final class ReviewListingSourceComposedAcceptance {
    static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    static final String PLATFORM=ReviewListingSourceScope.CALLER,LISTING=ReviewListingSourceScope.LISTING;
    static final String BASE="/platform-operations/reviews",SOURCE=ReviewListingSourceScope.PATH,REPORT="/platform-operations/analytics/sales-reports/v1/months/";
    static final long A=113,B=114,C=115,REVOKE=116,ONLY_SALES=118,ONLY_REVIEW=119,MOVE=120,NO_ROLE=122;
    static final String MONTH="2026-11",UNKNOWN_MONTH="2026-12";
    static final Path OUT=Path.of(System.getProperty("review.source.output","target/review-listing-source-composed"));
    static void output(String n,JsonNode v)throws Exception{Files.createDirectories(OUT);Files.writeString(OUT.resolve(n+".json"),JSON.writeValueAsString(v));}
    static long at(String iso){return Instant.parse(iso).toEpochMilli();}
    static String reportPath(String month){return REPORT+month+"?scope=STORE";}
    static String sourcePath(JsonNode report){
        return SOURCE+"?month="+report.path("month").asText()+"&reportId="+report.path("reportId").asText()+"&reportVersion="+report.path("version").asLong()
                +"&reportDigest="+report.path("factWatermark").asText();
    }
    static String recheck(String path,JsonNode first){
        return path+"&sourceRef="+first.path("sourceRef").asText()+"&sourceVersion="+first.path("sourceVersion").asText()+"&sourceDigest="+first.path("sourceDigest").asText();
    }
    static <T>T wire(T value,Class<T> type){
        try{var serializer=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();var bytes=new java.io.ByteArrayOutputStream();
            var out=serializer.serialize(null,bytes);out.writeObject(value);out.flushBuffer();
            return serializer.deserialize(null,new java.io.ByteArrayInputStream(bytes.toByteArray())).readObject(type);
        }catch(Exception failed){throw new IllegalStateException("ISOLATED_PRODUCTION_WIRE",failed);}
    }
    @SuppressWarnings("unchecked") static <T>T tx(T target,DataSourceTransactionManager manager){
        var pf=new ProxyFactory(target);pf.setProxyTargetClass(true);
        pf.addAdvice(new TransactionInterceptor(manager,new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));return (T)pf.getProxy();
    }
    static final class Http {
        final SalesReportAuthFixture auth;final KeyPair gateway;
        Http(SalesReportAuthFixture auth,KeyPair gateway){this.auth=auth;this.gateway=gateway;}
        JsonNode call(MockMvc mvc,long who,String audience,String method,String path,Object data,int expected)throws Exception{
            var body=data==null?"":JSON.writeValueAsString(data);
            var response=mvc.perform(SalesReportComposedAcceptance.signed(auth.provider,auth,gateway,who,audience,method,path,body)).andReturn().getResponse();
            assertEquals(expected,response.getStatus(),response.getContentAsString());
            var result=JSON.readTree(response.getContentAsString());assertEquals(expected==200,result.path("success").asBoolean(),result.toString());
            if(expected!=200)assertTrue(result.path("data").isNull()||result.path("data").isMissingNode());
            return expected==200?result.path("data"):result;
        }
        JsonNode get(MockMvc mvc,long who,String path)throws Exception{return call(mvc,who,PLATFORM,"GET",path,null,200);}
        JsonNode post(MockMvc mvc,long who,String audience,String path,Object data)throws Exception{return call(mvc,who,audience,"POST",path,data,200);}
    }
    static String platformState(JdbcTemplate j)throws Exception{
        var all=new TreeMap<String,List<String>>();
        for(String table:List.of("business_sales_report_head","business_sales_report_version","business_sales_report_request","business_sales_report_refresh",
                "store_review_matter","store_review_plan_revision","store_review_action","store_review_idempotency")){
            var rows=new ArrayList<String>();for(var r:j.queryForList("SELECT * FROM "+table))rows.add(JSON.writeValueAsString(new TreeMap<>(r)));
            Collections.sort(rows);all.put(table,rows);
        }
        return com.bkanent.common.sales.SalesReportFacts.digest(List.of(JSON.writeValueAsString(all)));
    }
    static void sameNoWrites(SalesReportListingFixture listing,JdbcTemplate j,String l,String p)throws Exception{
        assertEquals(l,listing.reviewSourceState());assertEquals(p,platformState(j));
    }
    static void exact(JsonNode r,JsonNode report,long org,long business,String status,Integer count){
        assertEquals("LISTING_SALES_ORIGIN_MONTH",r.path("sourceKind").asText());assertEquals(status,r.path("status").asText());
        assertEquals(Long.toString(COMPANY),r.path("companyId").asText());assertEquals(Long.toString(org),r.path("storeOrgId").asText());
        assertEquals(Long.toString(business),r.path("storeBusinessId").asText());assertEquals(report.path("month"),r.path("month"));
        assertEquals(report.path("reportId"),r.path("reportId"));assertEquals(report.path("version").asLong(),r.path("reportVersion").asLong());
        assertEquals(report.path("factWatermark"),r.path("sourceDigest"));assertEquals(report.path("factWatermark"),r.path("reportDigest"));
        assertEquals(4,r.path("factTypes").size());assertTrue(r.path("verificationOnly").asBoolean());assertEquals(1,r.path("sourceContractVersion").asInt());
        assertEquals(2,r.path("salesFactsVersion").asInt());
        if(count==null){assertTrue(r.path("matchedFactCount").isNull());assertTrue(r.path("reportMatches").isNull());assertFalse(r.path("unknownReasons").isEmpty());}
        else{assertEquals(count.intValue(),r.path("matchedFactCount").asInt());assertTrue(r.path("reportMatches").asBoolean());assertTrue(r.path("unknownReasons").isEmpty());}
        assertTrue(r.path("sourceRef").asText().matches("[a-f0-9]{64}"));assertTrue(r.path("sourceVersion").asText().matches("[a-f0-9]{64}"));
        for(String privateField:List.of("facts","dealId","listingId","actorId","brokerId","contractAmountYuan","signature","scopeDigest","projectionRef","providerToken"))assertFalse(r.has(privateField),privateField);
    }
    public static void main(String[] args)throws Exception{
        var keys=KeyPairGenerator.getInstance("Ed25519");var gateway=keys.generateKeyPair();var salesKey=keys.generateKeyPair();var reviewKey=keys.generateKeyPair();var sourceKey=keys.generateKeyPair();
        var readRoles=List.of(STORE,READ,CREATE,PLAN_WRITE,PLAN_CONFIRM,OBSERVATION_READ);
        var buyerRoles=List.of("listing.commission.read.own","listing.commission.confirm.own",ListingCommissionRefundScopeReceipt.READ_OWN,
                ListingCommissionRefundScopeReceipt.REQUEST_OWN,ListingCommissionRefundScopeReceipt.REGISTER_OWN);
        var fx=new SalesReportAuthFixture(gateway,salesKey,reviewKey,null,null,sourceKey,List.of(
                new Actor(A,null,COMPANY,STORE_A,BUSINESS_A,readRoles),new Actor(B,null,COMPANY,STORE_B,BUSINESS_B,readRoles),
                new Actor(C,null,COMPANY,STORE_C,BUSINESS_C,readRoles),new Actor(REVOKE,null,COMPANY,STORE_A,BUSINESS_A,readRoles),
                new Actor(MOVE,null,COMPANY,STORE_A,BUSINESS_A,readRoles),new Actor(ONLY_SALES,null,COMPANY,STORE_A,BUSINESS_A,List.of(STORE)),
                new Actor(ONLY_REVIEW,null,COMPANY,STORE_A,BUSINESS_A,List.of(READ)),new Actor(NO_ROLE,null,COMPANY,STORE_A,BUSINESS_A,List.of()),
                new Actor(BUYER,BUYER_BROKER,COMPANY,STORE_A,BUSINESS_A,buyerRoles),
                new Actor(SELLER,SELLER_BROKER,COMPANY,STORE_B,BUSINESS_B,List.of("listing.commission.read.own","listing.commission.confirm.own")),
                new Actor(REFUND_REVIEWER,null,COMPANY,STORE_C,BUSINESS_C,List.of(ListingCommissionRefundScopeReceipt.READ_STORE,ListingCommissionRefundScopeReceipt.REVIEW_STORE))));
        var http=new Http(fx,gateway);var clock=Clock.systemUTC();var authority=Map.of("sales32-auth",fx.authority.getPublic());
        var encoded=Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(fx.authority.getPublic()));
        try(var listing=new SalesReportListingFixture(fx.authority,salesKey)){
            var earlier=listing.seed(31,true,true,true,"100.00",at("2026-10-15T08:00:00Z"),at("2026-10-15T09:00:00Z"),at("2026-10-31T16:10:00Z"));
            listing.seed(32,false,true,true,"700.00",at("2026-10-31T16:01:00Z"),at("2026-11-02T04:00:00Z"),0);
            listing.seed(33,false,true,false,"300.00",at("2026-11-03T09:00:00Z"),at("2026-11-03T10:00:00Z"),0);
            listing.seed(34,false,true,true,"200.00",at("2026-11-30T16:01:00Z"),at("2026-12-01T04:00:00Z"),0);
            var ds=new DriverManagerDataSource("jdbc:h2:mem:review-source-platform-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
            var j=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);
            SalesReportComposedAcceptance.installPlatformReportSchema(j);JdbcReviewRepositoryTest.createTables(j);
            var reports=new SalesReportRepository(j,JSON,tm);
            var lkeys=Map.of("sales32-listing",listing.keys.getPublic());
            var salesAccess=new SalesReportAccessClient(fx.provider::checkSalesReportScope,listing.provider::read,listing.provider::refreshRegistered,
                    "platform-sales-report-current",salesKey.getPrivate(),authority,lkeys,clock);
            var reportProps=new AnalyticsAuthorizationProperties();reportProps.setEnabled(true);reportProps.setAuthorityPublicKeys(encoded);
            var salesHttp=MockMvcBuilders.standaloneSetup(new SalesReportController(new SalesReportService(salesAccess,reports)))
                    .setControllerAdvice(new SalesReportExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(new BusinessAuthorizationIngressFilter(reportProps)).build();
            var reviewProps=new BusinessReviewAuthorizationProperties();reviewProps.setEnabled(true);reviewProps.setAuthorityPublicKeys(encoded);
            var filters=new BusinessReviewAuthorizationIngressFilter(reviewProps);
            var original=tx(new JdbcReviewRepository(j,JSON),tm);
            var domain=tx(new ReviewApplicationService(original,new FormalReviewSource(reports),new VerifiedStoreScopeAdapter(),(ReviewAssigneePort)null,new ObservationCalculator(),JSON),tm);
            var originalHttp=MockMvcBuilders.standaloneSetup(new ReviewController(domain)).setControllerAdvice(new ReviewExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(filters).build();
            var provider=listing.reviewSource(sourceKey,true,clock);
            for(var shared:List.of(fx.authority.getPrivate(),listing.keys.getPrivate()))
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->new ReviewListingSourceAccess(
                        fx.provider::checkReviewListingSourceScope,provider::read,authority,lkeys,"review-listing-source-platform",shared,clock)).code());
            var disabledProvider=listing.reviewSource(sourceKey,false,clock);
            var expiredProvider=listing.reviewSource(sourceKey,true,Clock.offset(clock,Duration.ofSeconds(20)));
            var failure=new AtomicBoolean();var revokeDuringRead=new AtomicBoolean();var replay=new AtomicBoolean();
            var lastScope=new AtomicReference<ReviewListingSourceScope.Receipt>();var lastProof=new AtomicReference<CallerProof>();
            var lastSummary=new AtomicReference<ReviewListingSourceFacts.Summary>();
            var access=new ReviewListingSourceAccess((target,originalBinding,digest,ingress,proof)->
                    wire(fx.provider.checkReviewListingSourceScope(wire(target,ReviewListingSourceScope.Target.class),wire(originalBinding,RequestBinding.class),digest,
                      wire(ingress,AuthzResponse.class),wire(proof,CallerProof.class)),ReviewListingSourceScope.Receipt.class),
                    (scope,proof)->{
                        if(failure.get())throw new IllegalStateException("ISOLATED_TRANSPORT_UNAVAILABLE");
                        if(replay.getAndSet(false))return lastSummary.get();
                        var response=wire(provider.read(wire(scope,ReviewListingSourceScope.Receipt.class),wire(proof,CallerProof.class)),ReviewListingSourceFacts.Summary.class);
                        lastScope.set(scope);lastProof.set(proof);lastSummary.set(response);
                        if(revokeDuringRead.getAndSet(false))fx.revoke(REVOKE,STORE);
                        return response;
                    },authority,lkeys,"review-listing-source-platform",sourceKey.getPrivate(),clock);
            var reviewSourceHttp=MockMvcBuilders.standaloneSetup(new ReviewListingSourceController(new ReviewListingSourceVerification(reports,access)))
                    .setControllerAdvice(new ReviewExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(filters).build();
            var closedHttp=MockMvcBuilders.standaloneSetup(new ReviewListingSourceController(new ReviewListingSourceVerification(reports,(ReviewListingSourceAccess)null)))
                    .setControllerAdvice(new ReviewExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(filters).build();
            var reportA=http.get(salesHttp,A,reportPath(MONTH));var reportB=http.get(salesHttp,B,reportPath(MONTH));var reportC=http.get(salesHttp,C,reportPath(MONTH));
            assertEquals(1,reportA.at("/metrics/signedCount").asInt());assertEquals(1,reportA.at("/metrics/completedCount").asInt());
            assertEquals(2,reportB.at("/metrics/signedCount").asInt());
            output("report-a",reportA);output("report-b",reportB);output("report-empty",reportC);
            String ap=sourcePath(reportA),bp=sourcePath(reportB),cp=sourcePath(reportC);
            var beforeListing=listing.reviewSourceState();var beforePlatform=platformState(j);
            output("platform-disabled",http.call(closedHttp,A,PLATFORM,"GET",ap,null,503));
            output("auth-disabled",http.call(reviewSourceHttp,A,PLATFORM,"GET",ap,null,503));
            fx.enableReviewSource(true);
            output("wrong-store",http.call(reviewSourceHttp,B,PLATFORM,"GET",ap,null,403));
            http.call(reviewSourceHttp,ONLY_REVIEW,PLATFORM,"GET",ap,null,403);http.call(reviewSourceHttp,ONLY_SALES,PLATFORM,"GET",ap,null,403);
            http.call(reviewSourceHttp,NO_ROLE,PLATFORM,"GET",ap,null,403);
            output("extra-field",http.call(reviewSourceHttp,A,PLATFORM,"GET",ap+"&storeId="+BUSINESS_B,null,403));
            http.call(reviewSourceHttp,A,PLATFORM,"GET",ap+"&factType=VIEWING",null,403);
            http.call(reviewSourceHttp,A,PLATFORM,"GET",ap+"&sourceRef="+"a".repeat(64),null,400);
            sameNoWrites(listing,j,beforeListing,beforePlatform);
            System.out.println("REVIEW_LISTING11_REAL_GATEWAY_AUTH_BOTH_ROLE_SCOPE_TARGET_QUERY_AND_DEFAULT_CLOSED_OK");
            var first=http.get(reviewSourceHttp,A,ap);exact(first,reportA,STORE_A,BUSINESS_A,"CURRENT",2);output("source-a",first);
            assertEquals(at("2026-10-31T16:00:00Z"),first.path("periodStartMs").asLong());assertEquals(at("2026-11-30T16:00:00Z"),first.path("periodEndMs").asLong());
            var p=lastProof.get();var s=lastScope.get();
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->disabledProvider.read(s,p)).code());
            assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->expiredProvider.read(s,p)).code());
            for(var shared:List.of(fx.authority.getPrivate(),sourceKey.getPrivate())){
                var wrongSigning=listing.reviewSource(sourceKey,true,clock,shared);
                assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->wrongSigning.read(s,p)).code());
            }
            System.out.println("REVIEW_LISTING11_INDEPENDENT_AUTH_PLATFORM_LISTING_SIGNING_KEYS_REJECT_SHARED_ROOTS_OK");
            var a2=http.get(reviewSourceHttp,A,recheck(ap,first));exact(a2,reportA,STORE_A,BUSINESS_A,"CURRENT",2);output("source-a-rechecked",a2);
            assertEquals(first.path("sourceVersion"),a2.path("sourceVersion"));assertEquals(first.path("sourceRef"),a2.path("sourceRef"));
            replay.set(true);output("old-proof-denied",http.call(reviewSourceHttp,A,PLATFORM,"GET",recheck(ap,first),null,409));
            var second=http.get(reviewSourceHttp,B,bp);exact(second,reportB,STORE_B,BUSINESS_B,"CURRENT",3);output("source-b",second);
            assertNotEquals(first.path("sourceRef"),second.path("sourceRef"));
            var empty=http.get(reviewSourceHttp,C,cp);exact(empty,reportC,STORE_C,BUSINESS_C,"EMPTY",0);output("source-empty",empty);
            failure.set(true);output("transport-unavailable",http.call(reviewSourceHttp,A,PLATFORM,"GET",ap,null,503));failure.set(false);
            fx.changeStore(MOVE,STORE_B);output("moved-denied",http.call(reviewSourceHttp,MOVE,PLATFORM,"GET",ap,null,403));
            revokeDuringRead.set(true);output("revoked-during-read",http.call(reviewSourceHttp,REVOKE,PLATFORM,"GET",ap,null,403));
            output("revoked-before-read",http.call(reviewSourceHttp,REVOKE,PLATFORM,"GET",ap,null,403));
            sameNoWrites(listing,j,beforeListing,beforePlatform);
            System.out.println("REVIEW_LISTING21_REAL_TWO_STORE_ORIGINAL_BEIJING_MONTH_EXACT_EMPTY_AND_RECHECK_NO_SOURCE_WRITES_OK");
            // 实际原佣金HTTP确认后，原月正确变化；读取旧版本绝不自动发布或写复盘。
            var fee=http.post(listing.feeHttp,BUYER,LISTING,"/listings/commissions/"+earlier.buyerFee()+"/confirm/v1",
                    Map.of("requestId","review-source-fee-confirm","expectedVersion",1,"commissionDataHash",listing.feeHash(earlier.buyerFee()),"confirmDecision",true));
            assertEquals("CONFIRMED",fee.path("status").asText());
            beforeListing=listing.reviewSourceState();beforePlatform=platformState(j);
            output("drift-commission",http.call(reviewSourceHttp,A,PLATFORM,"GET",recheck(ap,first),null,409));sameNoWrites(listing,j,beforeListing,beforePlatform);
            var reportAfterFee=http.get(salesHttp,A,reportPath(MONTH));assertEquals(reportA.path("version").asLong()+1,reportAfterFee.path("version").asLong());
            var afterFee=http.get(reviewSourceHttp,A,sourcePath(reportAfterFee));exact(afterFee,reportAfterFee,STORE_A,BUSINESS_A,"CURRENT",2);
            output("source-after-commission",afterFee);assertEquals(first.path("sourceRef"),afterFee.path("sourceRef"));
            assertNotEquals(first.path("sourceDigest"),afterFee.path("sourceDigest"));assertNotEquals(first.path("sourceVersion"),afterFee.path("sourceVersion"));
            fx.changeStore(BUYER,STORE_C);
            long voidAt=System.currentTimeMillis();listing.confirmVoid(earlier,listing.proposeVoid(earlier,voidAt),voidAt);
            var reportBeforeRefund=http.get(salesHttp,A,reportPath(MONTH));
            var beforeRefund=http.get(reviewSourceHttp,A,sourcePath(reportBeforeRefund));exact(beforeRefund,reportBeforeRefund,STORE_A,BUSINESS_A,"CURRENT",2);
            var request=http.post(listing.refundHttp,BUYER,LISTING,"/listings/commissions/"+earlier.buyerFee()+"/refunds/requests/v1",
                    Map.of("requestId","review-source-refund-request","expectedCommissionVersion",2,"commissionDataHash",listing.feeHash(earlier.buyerFee()),
                    "dealId",earlier.signing(),"feeSide","BUYER","requestedAmountYuan","0.60","reason","隔离合成作废退款"));
            String refundRoot="/listings/commission-refunds/"+request.path("refundRequestId").asText();
            var approval=http.post(listing.refundHttp,REFUND_REVIEWER,LISTING,refundRoot+"/decision/v1",Map.of("requestId","review-source-refund-approve",
                    "expectedVersion",1,"refundRequestHash",request.path("factHash").asText(),"decision","APPROVE"));
            var actual=http.post(listing.refundHttp,BUYER,LISTING,refundRoot+"/actual/v1",Map.of("requestId","review-source-refund-actual",
                    "expectedVersion",2,"refundApprovalId",approval.path("decisionId").asText(),"expectedCommissionVersion",2,
                    "amountYuan","0.60","refundedAt",Instant.now().toString(),"evidenceRef","synthetic-review-source"));
            assertEquals("ACTUAL_REFUND_CONFIRMED",actual.path("kind").asText());
            var verified=http.call(listing.refundHttp,BUYER,LISTING,"GET",refundRoot+"/v1",null,200);
            assertEquals("ISOLATED_SIMULATION",verified.path("verificationSourceKind").asText());
            beforeListing=listing.reviewSourceState();beforePlatform=platformState(j);
            output("drift-refund",http.call(reviewSourceHttp,A,PLATFORM,"GET",recheck(sourcePath(reportBeforeRefund),beforeRefund),null,409));
            sameNoWrites(listing,j,beforeListing,beforePlatform);
            var reportFinal=http.get(salesHttp,A,reportPath(MONTH));assertEquals("0.60",reportFinal.at("/metrics/confirmedRefundYuan").asText());
            var latest=http.get(reviewSourceHttp,A,sourcePath(reportFinal));exact(latest,reportFinal,STORE_A,BUSINESS_A,"CURRENT",2);
            output("report-final",reportFinal);output("source-after-refund",latest);
            assertNotEquals(beforeRefund.path("sourceVersion"),latest.path("sourceVersion"));assertNotEquals(beforeRefund.path("sourceDigest"),latest.path("sourceDigest"));
            assertEquals(reportC,http.get(salesHttp,C,reportPath(MONTH)));
            // 真正旧未确认归属数据：无本店确证，不当作空或零；仍由正式报告的原覆盖规则表达。
            listing.seed(35,false,false,false,"100.00",at("2026-12-05T01:00:00Z"),at("2026-12-05T02:00:00Z"),0);
            var unknownReport=http.get(salesHttp,C,reportPath(UNKNOWN_MONTH));var unknown=http.get(reviewSourceHttp,C,sourcePath(unknownReport));
            exact(unknown,unknownReport,STORE_C,BUSINESS_C,"UNKNOWN",null);output("source-unknown",unknown);output("report-unknown",unknownReport);
            assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM store_review_matter",Integer.class));
            System.out.println("REVIEW_LISTING22_ACTUAL_COMMISSION_REFUND_VERSION_DRIFT_UNKNOWN_PERMISSION_AND_DEPENDENCY_DISTINCT_OK");
            // 原正常业务依旧使用已发布同域月报，不因新增只读入口改成必经网络； source失败本身不创造事项。
            var matter=http.post(originalHttp,A,PLATFORM,BASE,Map.of("storeId",BUSINESS_A,"month",MONTH,
                    "reportId",reportFinal.path("reportId").asText(),"reportVersion",reportFinal.path("version").asLong(),"requestId","review-source-original-matter"));
            assertEquals(reportFinal.path("reportId"),matter.path("reportId"));assertEquals("NOT_CONNECTED",matter.at("/evidence/0/attributes/directViewingSource").asText());
            output("workbench-original-matter",matter);output("workbench-original-list",http.get(originalHttp,A,BASE));
            beforeListing=listing.reviewSourceState();beforePlatform=platformState(j);
            failure.set(true);http.call(reviewSourceHttp,A,PLATFORM,"GET",sourcePath(reportFinal),null,503);failure.set(false);
            http.call(reviewSourceHttp,A,PLATFORM,"GET",sourcePath(reportA),null,409);
            assertEquals(matter,http.get(originalHttp,A,BASE+"/"+matter.path("reviewId").asText()));
            sameNoWrites(listing,j,beforeListing,beforePlatform);assertEquals(1,j.queryForObject("SELECT COUNT(*) FROM store_review_matter",Integer.class));
            output("isolation",JSON.valueToTree(Map.of("dataMode","ISOLATED_SYNTHETIC","targetMySql","NOT_RUN","realExternalFinance","NOT_CONNECTED",
                    "listingSource","ACTUAL_DOMAIN_READ_H2","wire","fastjson2ctor","sourceReadWrites",0,"originalReviewCount",1)));
            System.out.println("REVIEW_LISTING31_ORIGINAL_CURRENT_REPORT_REVIEW_UNCHANGED_ALL_SOURCE_CHECKS_ISOLATED_NO_WRITES_OK");
        }
    }
}
