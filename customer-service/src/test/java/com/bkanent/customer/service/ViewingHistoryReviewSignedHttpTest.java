package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.common.rpc.ListingDirectActualViewingRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.ViewingHistoryReviewController;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ViewingHistoryReviewSignedHttpTest {
    @org.junit.jupiter.api.io.TempDir Path closedFiles;

    @Test void authenticHttpKeepsOldFactsAndOriginalMonthAndNeverLetsPendingOrAnomalyCount() throws Exception {
        String opt=System.getenv("BK_VIEW_MONTH_JDBC_URL");
        boolean nativeMysql=opt!=null;
        String url=nativeMysql?opt:"jdbc:h2:file:"+closedFiles.resolve("viewing")+";MODE=MySQL;DB_CLOSE_DELAY=-1";
        String user=nativeMysql?System.getenv("BK_VIEW_MONTH_DB_USER"):"sa";
        String pass=nativeMysql?System.getenv("BK_VIEW_MONTH_DB_PASSWORD"):"";
        Path restart=nativeMysql?Path.of(System.getenv("BK_VIEW_MONTH_RESTART_SCRIPT")):null;
        if(nativeMysql) {
            assertTrue(url.matches("jdbc:mysql://127[.]0[.]0[.]1:[1-9][0-9]{0,4}/bk_month_fixture[?]sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),"只允许隔离回环库");
            assertTrue("month_fixture".equals(user) && pass!=null && pass.matches("[0-9a-f]{64}"),"只允许本轮一次性数据库账号");
            assertTrue(restart.isAbsolute() && Files.isExecutable(restart) && restart.getFileName().toString().equals("restart.sh")
                    && restart.getParent().getFileName().toString().startsWith("month-mysql."),"只允许本轮原生冷启封套");
        }
        var db=new org.springframework.jdbc.datasource.DriverManagerDataSource(url,user,pass);
        try {
            var jdbc=new JdbcTemplate(db);
            if(nativeMysql) {
                String dbVersion=jdbc.queryForObject("SELECT VERSION()",String.class);
                assertTrue(dbVersion!=null && dbVersion.startsWith("8.4.11"),"必须使用本轮原生 MySQL 8.4.11");
            } else jdbc.execute("SET MODE MySQL");
            Path file=Path.of("scripts/verification/fixtures/customer-viewing-history-isolated.sql");
            if(!Files.isRegularFile(file))file=Path.of("..").resolve(file);
            if(nativeMysql) {
                String ddl=Files.readString(file).replace("CREATE INDEX IF NOT EXISTS ","CREATE INDEX ");
                new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(java.nio.charset.StandardCharsets.UTF_8))).execute(db);
            } else new ResourceDatabasePopulator(new FileSystemResource(file)).execute(db);
            var tx=new JdbcTransactionManager(db);
            var json=new ObjectMapper().findAndRegisterModules();
            var gateway=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var service=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var month=YearMonth.now(ZoneId.of("Asia/Shanghai")).minusMonths(1);
            long when=month.atDay(12).atStartOfDay(ZoneId.of("Asia/Shanghai")).plusHours(16).toInstant().toEpochMilli();
            String temp="01b3a174-5700-41b6-8e02-1b9c632b79d1";
            String old="d2038207-2717-4293-9e3a-2767c75b9ab4";
            jdbc.execute("CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,profile_type VARCHAR(16),owner_user_id BIGINT,broker_id BIGINT,deleted INT,identity_revision BIGINT)");
            jdbc.execute("CREATE TABLE customer_profile_original_store(profile_id BIGINT,profile_type VARCHAR(16),company_id BIGINT,initial_owner_user_id BIGINT,initial_broker_id BIGINT,created_ms BIGINT,initial_identity_revision BIGINT,ingress_binding_sha256 CHAR(64))");
            jdbc.execute("CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,customer_id BIGINT,listing_id BIGINT,deleted INT,validation_state VARCHAR(32),checked_at TIMESTAMP,owner_user_id BIGINT,broker_id BIGINT,checked_listing_version VARCHAR(30),verification_generation BIGINT)");
            jdbc.execute("CREATE TABLE customer_inquiry_day_store_origin(inquiry_id BIGINT,listing_id BIGINT,verified_at_epoch BIGINT,receipt_digest CHAR(64),actor_user_id BIGINT,broker_id BIGINT,company_id BIGINT)");
            jdbc.execute("CREATE TABLE customer_actual_viewing_trip(trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,buyer_id BIGINT,broker_id BIGINT,owner_user_id BIGINT,recorded_ms BIGINT,request_id VARCHAR(96),request_hash BINARY(32),UNIQUE(owner_user_id,request_id))");
            jdbc.execute("CREATE TABLE customer_actual_viewing_item(trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,listing_id BIGINT,time_basis VARCHAR(40),anomaly_reason VARCHAR(100),occurred_ms BIGINT,ordinal_no INT,source_inquiry_id BIGINT,checked_listing_version VARCHAR(255),intention VARCHAR(240),liked VARCHAR(1000),concerns VARCHAR(1000),next_step VARCHAR(1000),PRIMARY KEY(trip_id,listing_id))");
            jdbc.execute("""
                CREATE TABLE customer_formal_viewing_registration_origin(
                 trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,listing_id BIGINT,inquiry_id BIGINT,inquiry_listing_version VARCHAR(255),inquiry_checked_at TIMESTAMP,
                 company_id BIGINT,actor_user_id BIGINT,broker_id BIGINT,recorded_ms BIGINT,occurred_claim_ms BIGINT,request_digest BINARY(32),
                 ingress_body_sha256 CHAR(64),signed_scope_sha256 CHAR(64),profile_id_at_registration BIGINT,profile_identity_revision_at_registration BIGINT,
                 PRIMARY KEY(trip_id,listing_id))
                """);
            jdbc.execute("CREATE TABLE customer_temporary_actual_viewing_trip(trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,temporary_buyer_ref VARCHAR(36),broker_id BIGINT,owner_user_id BIGINT,recorded_ms BIGINT,request_id VARCHAR(96),request_hash BINARY(32),UNIQUE(owner_user_id,request_id))");
            jdbc.execute("CREATE TABLE customer_temporary_actual_viewing_item(trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,listing_id BIGINT,time_basis VARCHAR(40),anomaly_reason VARCHAR(100),occurred_ms BIGINT,business_count_eligible INT,ordinal_no INT,verified_listing_version BIGINT,intention VARCHAR(240),liked VARCHAR(1000),concerns VARCHAR(1000),next_step VARCHAR(1000),PRIMARY KEY(trip_id,listing_id))");
            for(var mig:List.of("20261210_customer_actual_viewing_feedback.sql","20261210_customer_temporary_actual_viewing_feedback.sql","20261228_customer_temporary_viewing_registration_origin.sql")) {
                Path feedbackDdl=Path.of("sql/migrations",mig);
                if(!Files.isRegularFile(feedbackDdl))feedbackDdl=Path.of("..").resolve(feedbackDdl);
                new ResourceDatabasePopulator(new FileSystemResource(feedbackDdl)).execute(db);
            }
            ViewingFeedbackFieldsFixture.install(db);
            jdbc.execute("CREATE TABLE customer_temporary_buyer_owner(buyer_ref VARCHAR(36),owner_user_id BIGINT,broker_id BIGINT,verified_ms BIGINT)");
            jdbc.update("INSERT INTO customer_profile VALUES(9,'CUSTOMER',21,41,0,1),(10,'CUSTOMER',21,41,0,1)");
            jdbc.update("INSERT INTO customer_profile_original_store VALUES (9,'CUSTOMER',50,21,41,?,1,?)",when-5000,"a".repeat(64));
            jdbc.update("INSERT INTO customer_listing_inquiry VALUES(111,9,77,0,'CONFIRMED',CURRENT_TIMESTAMP,21,41,'3',0),(112,9,78,0,'CONFIRMED',CURRENT_TIMESTAMP,21,41,'3',0)");
            jdbc.update("INSERT INTO customer_inquiry_day_store_origin VALUES(111,77,?,?,21,41,50),(112,78,?,?,21,41,50)",when/1000-4,"b".repeat(64),when/1000-4,"c".repeat(64));
            jdbc.update("INSERT INTO customer_temporary_buyer_owner VALUES(?,21,41,?)",temp,when-4000);
            jdbc.update("INSERT INTO customer_actual_viewing_trip(trip_id,buyer_id,broker_id,owner_user_id,recorded_ms) VALUES(?,9,41,21,?)",old,when+3000);
            jdbc.update("INSERT INTO customer_actual_viewing_item(trip_id,listing_id,time_basis,anomaly_reason,occurred_ms) VALUES(?,77,'AFTER_SIGNING_APPROVAL_DAY_ANOMALY','已签约次日异常',?)",old,when+2134);
            var client=new ViewingHistoryAuthorityClient((request,caller)->{
                var now=Instant.now();AuthzSignature.verifyCallerProof(caller,"customer-service","auth-service",
                        request.target().rpcOperation(),caller.requestId(),request.hash(),caller.nonce(),
                        Set.of(request.target().rpcOperation()),Map.of("customer-history",service.getPublic()),now);
                request.requireOriginal(now);
                long who=Long.parseLong(request.ingress().context().actorId());
                if((request.target().phase()==ViewingHistoryReviewProof.Phase.REVIEW || request.target().phase()==ViewingHistoryReviewProof.Phase.READ_REVIEW || request.target().phase()==ViewingHistoryReviewProof.Phase.REVIEW_QUEUE) && who!=30L)
                    throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                if(request.target().anomaly() && who!=32L) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                var source=new ListingRegistrationDayStoreReceipt.Store(71,881,1881,1);
                var work=new ListingRegistrationDayStoreReceipt.Store(72,882,1882,1);
                var days=request.target().occurrences().stream().map(t->new ViewingHistoryReviewProof.Day(t,source,work)).toList();
                return ViewingHistoryReviewProof.Receipt.issue(request,caller,who,50,request.target().anomaly()?881:882,days,request.target().queue()?List.of(new ViewingHistoryReviewProof.BrokerRef(21,41)):List.of(),now,"auth-history",authority.getPrivate());
            },"customer-history",service.getPrivate(),Map.of("auth-history",authority.getPublic()),Clock.systemUTC());
            var unrestored=new java.util.concurrent.atomic.AtomicBoolean(false);
            var relistedGap=new java.util.concurrent.atomic.AtomicBoolean(false);
            var formal=new ListingActualViewingClient("test","test-local-listing-fenced-reads-only");
            var temporary=new ListingDirectActualViewingClient("test","test-local-listing-fenced-reads-only");
            ReflectionTestUtils.setField(formal,"listings",(ListingActualViewingRpcService)(request,wire,auth)->{
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals(request.authorizationEvidenceHash(),AuthzCanonicalHash.signedResponseHash(auth));
                if(unrestored.get())throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT);
                return new ListingActualViewingRpcService.Result(1,request.requestId(),request.listingId(),3,request.occurredMs(),
                    request.listingId()==78 ? ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY
                            : ListingActualViewingRpcService.Disposition.SIGNING_APPROVAL_DAY);
            });
            ReflectionTestUtils.setField(temporary,"listings",(ListingDirectActualViewingRpcService)(request,wire,auth)->{
                if(unrestored.get())throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT);
                return new ListingActualViewingRpcService.Result(1,request.requestId(),request.listingId(),request.expectedListingVersion(),request.occurredMs(),
                        relistedGap.get()?ListingActualViewingRpcService.Disposition.RELISTED_GAP_VIEWING:
                        request.listingId()==82 ? ListingActualViewingRpcService.Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY
                            : ListingActualViewingRpcService.Disposition.BEFORE_SIGNING_APPROVAL);
            });
            var domain=org.mockito.Mockito.spy(new ViewingHistoryReviewService(jdbc,client,formal,temporary,tx,json));
            var months=new CustomerOwnViewingMonthService(jdbc);months.enableIsolatedHistory(domain);
            var feedback=new CustomerActualViewingFeedbackService(jdbc);feedback.useIsolatedHistory(domain);
            var fp=new org.springframework.aop.framework.ProxyFactory(feedback);
            fp.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(tx,
                    new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
            var feedbackApi=(CustomerActualViewingFeedbackService)fp.getProxy();
            var ordinaryFormal=new CustomerActualViewingService(jdbc,formal,tx,new ViewingRegistrationMonthPolicy());
            var ordinaryTemp=new CustomerTemporaryActualViewingService(jdbc,temporary,tx,new ViewingRegistrationMonthPolicy());
            var lifecycle=new ViewingLifecycleService(jdbc,ordinaryFormal,formal,temporary,tx);
            lifecycle.useIsolatedHistory(domain);
            ordinaryFormal.useIsolatedViewingHistory(domain);ordinaryTemp.useIsolatedViewingHistory(domain);
            var anomalies=new ViewingAnomalyService(jdbc,client);ordinaryTemp.useIsolatedAnomalies(anomalies);
            ordinaryTemp.useRegistrationOrigin(new TemporaryViewingRegistrationOrigin(jdbc));
            var mvc=MockMvcBuilders.standaloneSetup(new ViewingHistoryReviewController(domain,months),
                    new com.bkanent.customer.controller.ViewingAnomalyController(anomalies),
                    new com.bkanent.customer.controller.CustomerOwnViewingMonthController(months),
                    new com.bkanent.customer.controller.CustomerActualViewingFeedbackController(feedbackApi),
                    new com.bkanent.customer.controller.CustomerTemporaryActualViewingFeedbackController(feedbackApi),
                    new com.bkanent.customer.controller.CustomerActualViewingController(ordinaryFormal),
                    new com.bkanent.customer.controller.CustomerTemporaryActualViewingController(ordinaryTemp),
                    new com.bkanent.customer.controller.ViewingLifecycleController(lifecycle))
                    .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new AuthzIngressFilter("/customers","customer-service",
                            AuthzContract.MAX_BODY_BYTES,Map.of("f",ServiceIdentityCrypto.encodePublicKey(gateway.getPublic())))).build();
            String base=ViewingHistoryReviewProof.BASE;
            String source="""
                {"requestId":"formal-1","expectedRevision":0,"buyerKind":"FORMAL","buyerRef":"9","actualConfirmed":true,
                 "items":[{"inquiryId":111,"occurredMs":%s,"concerns":"原说明"}]}
                """.formatted(when);
            var broker=Map.of("COMPANY",50L,"ORG_STORE",882L,"STORE",1882L,"BROKER",41L);
            var manager=Map.of("COMPANY",50L,"ORG_STORE",882L,"STORE",1882L);
            var other=Map.of("COMPANY",50L,"ORG_STORE",881L,"STORE",1881L);
            var submit=List.of(ViewingHistoryReviewProof.SUBMIT);
            var review=List.of(ViewingHistoryReviewProof.REVIEW);
            var summary=List.of(CustomerActualViewingService.READ,CustomerTemporaryBuyerService.READ);
            // 真实 Listing 尚未恢复时，正式历史补录不得创建待审/计数/报告。
            unrestored.set(true);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,source.replace("formal-1","formal-no-relist"),21,broker,submit))
                .andExpect(status().isConflict());
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_case",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_month_report_version",Integer.class));
            unrestored.set(false);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,source.replace("111","112"),21,broker,submit)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,source.replace(Long.toString(when),Long.toString(when+2134)),21,broker,submit))
                    .andExpect(status().isConflict());
            String id=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,source,21,broker,submit))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("PENDING")).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            String ownMaterial=base+"/"+id+"/material",reviewMaterial=base+"/"+id+"/review-material";
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/mine?limit=1","",21,broker,summary))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].caseInfo.caseId").value(id));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/review?limit=1","",30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].caseInfo.caseId").value(id));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/review","",31,other,review)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/review","",21,broker,summary)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",reviewMaterial,"",30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.canReview").value(true))
                    .andExpect(jsonPath("$.data.material.items[0].attributedStore").value("881"))
                    .andExpect(jsonPath("$.data.material.items[0].workingStore").value("882"))
                    .andExpect(jsonPath("$.data.material.items[0].listingReceipt").doesNotExist());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",reviewMaterial,"",31,other,review)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",ownMaterial,"",30,manager,summary)).andExpect(status().isForbidden());
            String monthPath=base+"/mine/months/"+month;
            String versions=monthPath+"/versions/";
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",versions+"latest","",21,broker,summary)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(0)).andExpect(jsonPath("$.data.anomalyListings").value(1));
            String decision=base+"/"+id+"/decision";
            var returned="{\"requestId\":\"return-1\",\"expectedRevision\":1,\"action\":\"RETURN\",\"reason\":\"说明需更正\"}";
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",decision,returned,31,other,review)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",decision,returned,30,manager,review)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("RETURNED"));
            var ownReadWrite=List.of(CustomerActualViewingService.READ,CustomerTemporaryBuyerService.READ,ViewingHistoryReviewProof.SUBMIT);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",ownMaterial,"",21,broker,ownReadWrite))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.canResubmit").value(true));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/review","",30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(0));
            var revised=source.replace("formal-1","formal-2").replace("\"expectedRevision\":0","\"expectedRevision\":1").replace("原说明","修订说明");
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+id+"/resubmit",revised,21,broker,submit)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.revision").value(2));
            String approve="{\"requestId\":\"approve-2\",\"expectedRevision\":2,\"action\":\"APPROVE\"}";
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",decision,approve.replace("approve-2","old-approve").replace("\"expectedRevision\":2","\"expectedRevision\":1"),30,manager,review))
                    .andExpect(status().isConflict());
            String arrived="c2064b2f-ce25-408a-af9e-27767e345b00";
            jdbc.update("INSERT INTO customer_actual_viewing_trip(trip_id,buyer_id,broker_id,owner_user_id) VALUES(?,9,41,21)",arrived);
            jdbc.update("INSERT INTO customer_actual_viewing_item(trip_id,listing_id,time_basis,anomaly_reason,occurred_ms) VALUES(?,77,'SIGNING_APPROVAL_DAY',NULL,?)",arrived,when);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",decision,approve,30,manager,review)).andExpect(status().isConflict());
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_month_report_version",Integer.class));
            jdbc.update("DELETE FROM customer_actual_viewing_item WHERE trip_id=?",arrived);
            jdbc.update("DELETE FROM customer_actual_viewing_trip WHERE trip_id=?",arrived);
            var pool=Executors.newFixedThreadPool(2);
            try {
                var a=pool.submit(()->mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",decision,approve,30,manager,review)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
                var b=pool.submit(()->mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",decision,approve,30,manager,review)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
                assertEquals(json.readTree(a.get(12,TimeUnit.SECONDS)).path("data"),json.readTree(b.get(12,TimeUnit.SECONDS)).path("data"));
            } finally {pool.shutdownNow();}
            var v1=report(mvc,gateway,json,versions+"1",21,broker,summary);
            var v2=report(mvc,gateway,json,versions+"latest",21,broker,summary);
            assertEquals(1,v1.path("version").intValue());assertEquals("BEFORE",v1.path("stage").asText());
            assertEquals(0,v1.at("/summary/eligibleListings").intValue());assertEquals(1,v1.at("/summary/anomalyListings").intValue());
            assertEquals(2,v2.path("version").intValue());assertEquals("AFTER",v2.path("stage").asText());
            assertEquals(1,v2.at("/summary/eligibleListings").intValue());assertEquals(id,v2.path("approvalCaseId").asText());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_month_report_version",Integer.class));
            var temporaryInput="""
                {"requestId":"temp-1","expectedRevision":0,"buyerKind":"TEMPORARY","buyerRef":"%s","actualConfirmed":true,
                 "items":[{"listingId":80,"listingVersion":4,"occurredMs":%s}]}
                """.formatted(temp,when+800);
            // 临客历史补录同样前置确切房源时点，不能借经理审核恢复原销售间隙。
            unrestored.set(true);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,temporaryInput.replace("temp-1","temp-no-relist"),
                21,broker,List.of(ViewingHistoryReviewProof.SUBMIT,CustomerTemporaryBuyerService.READ,"listing.read")))
                .andExpect(status().isConflict());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_case",Integer.class));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_month_report_version",Integer.class));
            unrestored.set(false);
            jdbc.update("INSERT INTO customer_temporary_actual_viewing_trip(trip_id,temporary_buyer_ref,broker_id,owner_user_id) VALUES(?,?,41,21)",arrived,temp);
            jdbc.update("INSERT INTO customer_temporary_actual_viewing_item(trip_id,listing_id,time_basis,anomaly_reason,occurred_ms,business_count_eligible) VALUES(?,80,'ON_SALE_AT_CHECK',NULL,?,1)",arrived,when+800);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,temporaryInput,21,broker,List.of(ViewingHistoryReviewProof.SUBMIT,CustomerTemporaryBuyerService.READ,"listing.read")))
                    .andExpect(status().isConflict());
            jdbc.update("DELETE FROM customer_temporary_actual_viewing_item WHERE trip_id=?",arrived);
            jdbc.update("DELETE FROM customer_temporary_actual_viewing_trip WHERE trip_id=?",arrived);
            // 复挂牌证据已存在时，旧月间隙的补登必须仍由原历史申请审核，不能计入当前月。
            relistedGap.set(true);
            String tmpId=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,temporaryInput,21,broker,
                    List.of(ViewingHistoryReviewProof.SUBMIT,CustomerTemporaryBuyerService.READ,"listing.read"))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            relistedGap.set(false);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+tmpId+"/decision",approve.replace("approve-2","temp-approve").replace("\"expectedRevision\":2","\"expectedRevision\":1"),30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleTrips").value(2)).andExpect(jsonPath("$.data.eligibleListings").value(2))
                    .andExpect(jsonPath("$.data.anomalyListings").value(1));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item WHERE occurred_store_org=881",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item WHERE case_id=? AND occurred_store_org=881 AND occurred_ms=? AND business_month=? AND counted_day_class='RELISTED_GAP_VIEWING'",Integer.class,tmpId,when+800,month.toString()));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_decision WHERE reviewer_store_org=882 AND verdict='APPROVE'",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_actual_viewing_item WHERE time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'",Integer.class));
            String original=jdbc.queryForObject("SELECT material FROM customer_viewing_history_revision WHERE case_id=? AND revision_no=1",String.class,id);
            assertEquals("SIGNING_APPROVAL_DAY",json.readTree(original).at("/items/0/listingReceipt/disposition").asText());
            assertEquals("原说明",json.readTree(original).at("/items/0/concerns").asText());
            // 两个真实普通入口在隔离库有各自的现行原行程，改月不复制或改写原实看和反馈。
            String fTrip="8fc7e941-c0cf-4f26-85ad-24392412bd4a", tTrip="2235cb2b-0d34-4b4b-9f31-09cdd85be38d";
            long recorded=System.currentTimeMillis()-1;
            long firstThisMonth=month.plusMonths(1).atDay(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
            long originalWhen=Math.max(firstThisMonth,recorded-1000);
            jdbc.update("INSERT INTO customer_actual_viewing_trip(trip_id,buyer_id,broker_id,owner_user_id,recorded_ms) VALUES(?,9,41,21,?)",fTrip,recorded);
            jdbc.update("INSERT INTO customer_actual_viewing_item(trip_id,listing_id,time_basis,occurred_ms,ordinal_no,source_inquiry_id,checked_listing_version,concerns) VALUES(?,77,'SIGNING_APPROVAL_DAY',?,1,111,'3','原有效行程')",fTrip,originalWhen);
            jdbc.update("INSERT INTO customer_temporary_actual_viewing_trip(trip_id,temporary_buyer_ref,broker_id,owner_user_id,recorded_ms) VALUES(?,?,41,21,?)",tTrip,temp,recorded);
            jdbc.update("INSERT INTO customer_temporary_actual_viewing_item(trip_id,listing_id,time_basis,occurred_ms,business_count_eligible,ordinal_no,verified_listing_version) VALUES(?,81,'ON_SALE_AT_CHECK',?,1,1,4)",tTrip,originalWhen);
            var formalFeedback=List.of(CustomerActualViewingFeedbackService.CONFIRM);
            var tempFeedback=List.of(CustomerActualViewingFeedbackService.CONFIRM_TEMPORARY,CustomerTemporaryBuyerService.READ);
            var tempWrite=List.of(ViewingHistoryReviewProof.SUBMIT,CustomerTemporaryBuyerService.READ,"listing.read");
            String currentMonth="/customers/actual-viewing-summary/mine/current-month/v1";
            String originalFormal="/customers/9/actual-viewings",originalTemp="/customers/temporary-buyers/"+temp+"/actual-viewings";
            String fFeedback=originalFormal+"/"+fTrip+"/items/77/feedback/v1",tFeedback=originalTemp+"/"+tTrip+"/items/81/feedback/v1";
            String oldFeedback=originalFormal+"/"+old+"/items/77/feedback/v1";
            String oldLifecycle=originalFormal+"/"+old+"/items/77/lifecycle/v1";
            String currentLifecycle=originalFormal+"/"+fTrip+"/items/77/lifecycle/v1";
            var lifecycleWrite=List.of(CustomerActualViewingService.WRITE);
            var lifecycleRead=List.of(CustomerActualViewingService.READ);
            String problem=json.createObjectNode().put("requestId","old-month-problem").put("expectedVersion",0).put("reason","封存问题说明").toString();
            var priorNote=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",oldLifecycle+"/problem-notes",problem,21,broker,lifecycleWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
            String monthCorrection=json.createObjectNode().put("requestId","same-month-correction").put("expectedVersion",0)
                    .put("occurredAt",Instant.ofEpochMilli(originalWhen+1).toString()).put("reason","当前月原日期复核").toString();
            var effectiveCorrected=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",currentLifecycle+"/time-correction",monthCorrection,21,broker,lifecycleWrite))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1)).andReturn().getResponse().getContentAsString()).path("data");
            String feedbackDraft="{\"requestId\":\"kept-formal\",\"expectedVersion\":0,\"confirmed\":true,\"concerns\":\"原已确认意见\"}";
            var preservedReturn=mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",fFeedback,feedbackDraft,21,broker,formalFeedback))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",tFeedback,feedbackDraft.replace("kept-formal","kept-temporary"),21,broker,tempFeedback))
                    .andExpect(status().isOk());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",oldFeedback,feedbackDraft.replace("kept-formal","sealed-by-month"),21,broker,formalFeedback))
                    .andExpect(status().isConflict());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentMonth,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleTrips").value(2));
            var moveFormal=json.createObjectNode().put("requestId","move-f-1").put("expectedRevision",0).put("buyerKind","FORMAL").put("buyerRef","9")
                    .put("actualConfirmed",true).put("sourceTripId",fTrip).put("sourceRecordedMs",recorded).put("correctionReason","原记录的实看月份录错");
            moveFormal.putArray("items").addObject().put("inquiryId",111).put("occurredMs",when+5100);
            var moveTemp=json.createObjectNode().put("requestId","move-t-1").put("expectedRevision",0).put("buyerKind","TEMPORARY").put("buyerRef",temp)
                    .put("actualConfirmed",true).put("sourceTripId",tTrip).put("sourceRecordedMs",recorded).put("correctionReason","临客实看日期录错");
            moveTemp.putArray("items").addObject().put("listingId",81).put("listingVersion",4).put("occurredMs",when+9100);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveFormal.deepCopy().put("sourceRecordedMs",recorded-1).toString(),21,broker,submit))
                    .andExpect(status().isConflict());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveFormal.deepCopy().put("correctionReason"," ").toString(),21,broker,submit))
                    .andExpect(status().isBadRequest());
            jdbc.update("UPDATE customer_temporary_actual_viewing_item SET business_count_eligible=NULL WHERE trip_id=?",tTrip);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveTemp.toString(),21,broker,tempWrite)).andExpect(status().isConflict());
            jdbc.update("UPDATE customer_temporary_actual_viewing_item SET business_count_eligible=1 WHERE trip_id=?",tTrip);
            String movedF=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveFormal.toString(),21,broker,submit))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.recordedMs").value(recorded)).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            // 真实临客房源证据是另一个授权动作，只有历史补录权限不能替代原房源读取。
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveTemp.toString(),21,broker,List.of(ViewingHistoryReviewProof.SUBMIT,CustomerTemporaryBuyerService.READ))).andExpect(status().isForbidden());
            String movedT=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveTemp.toString(),21,broker,tempWrite))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.recordedMs").value(recorded)).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveFormal.deepCopy().put("requestId","not-a-second-case").toString(),21,broker,submit))
                    .andExpect(status().isConflict());
            assertEquals(json.readTree(preservedReturn).path("data"),json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",fFeedback,feedbackDraft,21,broker,formalFeedback))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data"));
            // 即使是尚未使用的星级，历史纠正待审/封存期间也不可另补。
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",tFeedback,"",21,broker,
                            List.of(CustomerActualViewingService.READ,CustomerTemporaryBuyerService.READ,CustomerActualViewingFeedbackService.CONFIRM_TEMPORARY)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.editability.sealed").value(true))
                    .andExpect(jsonPath("$.data.editability.ratingAvailable").value(false));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",tFeedback,
                    "{\"requestId\":\"after-move-temp\",\"expectedVersion\":1,\"confirmed\":true,\"rating\":3}",21,broker,tempFeedback))
                    .andExpect(status().isConflict());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentMonth,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(0));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(2));
            String mf=base+"/"+movedF+"/decision",mt=base+"/"+movedT+"/decision";
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",mf,returned.replace("return-1","move-f-return"),30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("RETURNED"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentMonth,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(0));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(2));
            var retry=moveFormal.deepCopy().put("requestId","move-f-2").put("expectedRevision",1).put("correctionReason","核对后重提原行程");
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+movedF+"/resubmit",retry.toString(),21,broker,submit)).andExpect(status().isOk());
            var moveApprove=approve.replace("approve-2","move-f-ok");
            assertEquals(3,report(mvc,gateway,json,versions+"latest",21,broker,summary).path("version").intValue());
            // 报告写入失败不能留下独立审核、封存事实或建立请求回执。
            jdbc.execute("ALTER TABLE customer_viewing_history_month_report_version ADD CONSTRAINT viewing_report_fixture_fail CHECK (eligible_listings<>3)");
            assertThrows(jakarta.servlet.ServletException.class,()->mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",mf,moveApprove,30,manager,review)));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_decision WHERE case_id=? AND verdict='APPROVE'",Integer.class,movedF));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item WHERE case_id=?",Integer.class,movedF));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_action WHERE request_id='move-f-ok'",Integer.class));
            assertEquals("PENDING",jdbc.queryForObject("SELECT record_state FROM customer_viewing_history_case WHERE case_id=?",String.class,movedF));
            jdbc.execute("ALTER TABLE customer_viewing_history_month_report_version DROP "+(nativeMysql?"CHECK ":"CONSTRAINT ")+"viewing_report_fixture_fail");
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",mf,moveApprove,30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",mt,approve.replace("approve-2","move-t-ok").replace("\"expectedRevision\":2","\"expectedRevision\":1"),30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleTrips").value(4)).andExpect(jsonPath("$.data.eligibleListings").value(4));
            var fReenter="{\"requestId\":\"do-not-reenter-formal\",\"items\":[{\"inquiryId\":111,\"occurredAt\":\""+Instant.ofEpochMilli(originalWhen)+"\"}]}";
            var tReenter="{\"requestId\":\"do-not-reenter-temp\",\"items\":[{\"listingId\":81,\"expectedListingVersion\":4,\"occurredAt\":\""+Instant.ofEpochMilli(originalWhen)+"\"}]}";
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",originalFormal,fReenter,21,broker,submit)).andExpect(status().isConflict());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",originalTemp,tReenter,21,broker,tempWrite)).andExpect(status().isConflict());
            org.mockito.Mockito.verify(domain).requireNoShiftedOrdinaryRepeat(ViewingHistoryReviewService.BuyerKind.FORMAL,21L,9L,77L,originalWhen);
            org.mockito.Mockito.verify(domain).requireNoShiftedOrdinaryRepeat(ViewingHistoryReviewService.BuyerKind.TEMPORARY,21L,temp,81L,originalWhen);
            org.mockito.Mockito.verify(domain).requireNewOrdinaryFeedback("FORMAL",java.util.UUID.fromString(old),Instant.ofEpochMilli(when+2134));
            org.mockito.Mockito.verify(domain,org.mockito.Mockito.times(2)).requireNewOrdinaryFeedback("TEMPORARY",java.util.UUID.fromString(tTrip),Instant.ofEpochMilli(originalWhen));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_actual_viewing_trip",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_actual_viewing_trip",Integer.class));
            assertEquals(originalWhen,jdbc.queryForObject("SELECT occurred_ms FROM customer_actual_viewing_item WHERE trip_id=?",Long.class,fTrip));
            assertEquals(originalWhen,jdbc.queryForObject("SELECT occurred_ms FROM customer_temporary_actual_viewing_item WHERE trip_id=?",Long.class,tTrip));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_actual_viewing_feedback WHERE trip_id=?",Integer.class,fTrip));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_actual_viewing_feedback WHERE trip_id=?",Integer.class,tTrip));
            String anomalyFormal=json.createObjectNode().put("requestId","exact-formal-anomaly").set("items",json.createArrayNode().add(
                    json.createObjectNode().put("inquiryId",112).put("occurredAt",Instant.ofEpochMilli(originalWhen).toString())
                    .put("anomalyReason","签约次日异常说明").put("concerns","不得披露的客户顾虑"))).toString();
            String anomalyTemporary=json.createObjectNode().put("requestId","exact-temporary-anomaly").set("items",json.createArrayNode().add(
                    json.createObjectNode().put("listingId",82).put("expectedListingVersion",4).put("occurredAt",Instant.ofEpochMilli(originalWhen).toString())
                    .put("anomalyReason","临客次日异常说明").put("concerns","不得披露的临客顾虑"))).toString();
            String aF=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",originalFormal,anomalyFormal,21,broker,submit))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/tripId").asText();
            String aT=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",originalTemp,anomalyTemporary,21,broker,tempWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/tripId").asText();
            var readGrant=List.of(ViewingHistoryReviewProof.ANOMALY_READ);
            String aBase=ViewingHistoryReviewProof.ANOMALIES;
            var gates=List.of(aBase+"/FORMAL/"+aF+"/78",aBase+"/TEMPORARY/"+aT+"/82");
            for(String gate:gates) {
                var data=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gate,"",32,other,readGrant))
                        .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                        .andExpect(jsonPath("$.data.businessCountEligible").value(false))
                        .andReturn().getResponse().getContentAsString()).path("data");
                assertEquals(4,data.size());assertEquals(originalWhen,data.path("occurredMs").longValue());
                assertEquals(gate.contains("/FORMAL/")?"签约次日异常说明":"临客次日异常说明",data.path("anomalyReason").asText());
                mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gate,"",30,manager,review)).andExpect(status().isForbidden());
                mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gate,"",33,other,readGrant)).andExpect(status().isForbidden());
                mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gate,"",32,Map.of("COMPANY",51L,"ORG_STORE",881L,"STORE",1881L),readGrant))
                        .andExpect(status().isForbidden());
            }
            for(String gate:List.of(aBase+"/FORMAL/"+old+"/77",aBase+"/TEMPORARY/"+tTrip+"/81",aBase+"/FORMAL/"+aF+"/77"))
                mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gate,"",32,other,readGrant)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentMonth,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(0)).andExpect(jsonPath("$.data.anomalyListings").value(2));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rehearsal_temporary_viewing_anomaly_origin WHERE trip_id=? AND listing_id=82 AND company_id=50",Integer.class,aT));
            // 正式只读专权沿现行原登记、有效时间和已封存历史事实；旧无签名历史不得推断。
            var liveMvc=MockMvcBuilders.standaloneSetup(new com.bkanent.customer.controller.ViewingAnomalyLiveController(
                    new ViewingAnomalyLiveService(jdbc,client,json)))
                    .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new AuthzIngressFilter("/customers","customer-service",
                            AuthzContract.MAX_BODY_BYTES,Map.of("f",ServiceIdentityCrypto.encodePublicKey(gateway.getPublic())))).build();
            var listed=json.readTree(liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase+"?limit=1","",32,other,readGrant))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                    .andReturn().getResponse().getContentAsString()).path("data");
            assertEquals(1,listed.path("items").size());assertFalse(listed.path("items").get(0).has("anomalyReason"));
            assertTrue(listed.path("nextBefore").isTextual());
            var all=json.readTree(liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase,"",32,other,readGrant))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data").path("items");
            assertEquals(2,all.size()); // 原历史未签入不得冒称可核验。
            for(String gate:gates) {
                liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gate,"",32,other,readGrant))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.data.businessCountEligible").value(false))
                        .andExpect(jsonPath("$.data.anomalyReason").value(gate.contains("/FORMAL/")?"签约次日异常说明":"临客次日异常说明"))
                        .andExpect(jsonPath("$.data.concerns").doesNotExist()).andExpect(jsonPath("$.data.buyerRef").doesNotExist());
                liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gate,"",33,other,readGrant)).andExpect(status().isForbidden());
            }
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase,"",30,manager,review)).andExpect(status().isForbidden());
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase+"/FORMAL/"+old+"/77","",32,other,readGrant)).andExpect(status().isForbidden());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_viewing_registration_origin WHERE trip_id=? AND listing_id=82",Integer.class,aT));
            var latest=report(mvc,gateway,json,versions+"latest",21,broker,summary);
            assertEquals(5,latest.path("version").intValue());assertEquals("AFTER",latest.path("stage").asText());
            assertEquals(movedT,latest.path("approvalCaseId").asText());assertEquals(4,latest.at("/summary/eligibleTrips").intValue());
            assertEquals(4,latest.at("/summary/eligibleListings").intValue());
            for (var otherOwner:List.of(Map.of("COMPANY",51L,"BROKER",41L),Map.of("COMPANY",50L,"BROKER",42L)))
                mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",versions+"1","",21,otherOwner,summary)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,Map.of("COMPANY",50L,"BROKER",42L),summary))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.eligibleListings").value(0));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",versions+"latest","",31,broker,summary)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/mine/months/"+month.plusMonths(1)+"/versions/latest","",21,broker,summary))
                    .andExpect(status().isBadRequest());
            assertEquals(5,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_month_report_version",Integer.class));
            if(nativeMysql) {
                var process=new ProcessBuilder(restart.toString()).inheritIO().start();
                if(!process.waitFor(60,TimeUnit.SECONDS)) { process.destroyForcibly();fail("原生隔离库冷启超时"); }
                assertEquals(0,process.exitValue(),"原生隔离库冷启失败");
            } else {
                jdbc.execute("SHUTDOWN");
                // 真正另一个 Java 进程重新创建 Customer 控制器；不能沿用旧实例缓存。
                String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
                Path childLog=closedFiles.resolve("viewing-lifecycle-cold-probe.log");
                var child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",classpath,
                        ViewingLifecycleColdProcessProbe.class.getName(),url.replace("DB_CLOSE_DELAY=-1","DB_CLOSE_DELAY=0"),old,priorNote.path("eventId").asText(),
                        fTrip,effectiveCorrected.path("eventId").asText()).redirectErrorStream(true).redirectOutput(childLog.toFile()).start();
                if(!child.waitFor(45,TimeUnit.SECONDS)){child.destroyForcibly();fail("新 JVM 生命周期回查超时");}
                String output=Files.readString(childLog);
                assertEquals(0,child.exitValue(),output);
                assertTrue(output.contains("VIEWING_LIFECYCLE_FRESH_JVM_SIGNED_READ_OK"));
                System.out.println("VIEWING_LIFECYCLE_FRESH_JVM_SIGNED_READ_OK");
            }
            // 冷库上的请求仍经过同一个真实 Customer 入口、Gateway 绑定和权限过滤，不仅是 SQL。
            assertEquals(priorNote,json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",oldLifecycle+"/problem-notes",problem,21,broker,lifecycleWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data"));
            assertEquals(effectiveCorrected,json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",currentLifecycle+"/time-correction",monthCorrection,21,broker,lifecycleWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentLifecycle+"/history","",21,broker,lifecycleRead))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1));
            System.out.println("VIEWING_LIFECYCLE_COLD_EFFECTIVE_AND_PROBLEM_NOTE_OK");
            assertEquals(v1,report(mvc,gateway,json,versions+"1",21,broker,summary));
            assertEquals(v2,report(mvc,gateway,json,versions+"2",21,broker,summary));
            assertEquals(latest,report(mvc,gateway,json,versions+"latest",21,broker,summary));
            var movedTempApprove=approve.replace("approve-2","move-t-ok").replace("\"expectedRevision\":2","\"expectedRevision\":1");
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",mt,movedTempApprove,30,manager,review)).andExpect(status().isOk());
            if(!nativeMysql) jdbc.execute("SHUTDOWN"); // 只读连接必须重新打开同一个持久文件。
            var readonly=new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    nativeMysql?url:url.replace("DB_CLOSE_DELAY=-1","DB_CLOSE_DELAY=0")+";IFEXISTS=TRUE;ACCESS_MODE_DATA=r",user,pass));
            assertEquals(5,readonly.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_month_report_version",Integer.class));
            System.out.println(nativeMysql?"HISTORICAL_VIEWING_REPORT_MYSQL_SIGNED_HTTP_FROZEN_OLD_AND_AFTER_COLD_OK"
                    :"HISTORICAL_VIEWING_REPORT_H2_SIGNED_HTTP_FROZEN_OLD_AND_AFTER_COLD_OK");
            assertEquals(4,readonly.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_case WHERE record_state='SEALED'",Integer.class));
            assertEquals(4,readonly.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item WHERE occurred_store_org=881 AND business_month=?",Integer.class,month.toString()));
            assertEquals(4,readonly.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_decision WHERE reviewer_store_org=882 AND verdict='APPROVE'",Integer.class));
            assertEquals(original,readonly.queryForObject("SELECT material FROM customer_viewing_history_revision WHERE case_id=? AND revision_no=1",String.class,id));
            System.out.println("SIGNED_HISTORICAL_VIEWING_TWO_REAL_HANDLERS_FROZEN_LISTING_EVIDENCE_ORIGINAL_MONTH_OK");
            assertEquals(2,readonly.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_month_correction",Integer.class));
            System.out.println(nativeMysql?"HISTORICAL_VIEWING_MYSQL_PHYSICAL_COLD_LEDGER_OK":"HISTORICAL_VIEWING_H2_PHYSICAL_READONLY_COLD_LEDGER_OK");
            assertEquals(1,readonly.queryForObject("SELECT COUNT(*) FROM customer_formal_viewing_registration_origin WHERE trip_id=? AND listing_id=78 AND company_id=50",Integer.class,aF));
            assertEquals(1,readonly.queryForObject("SELECT COUNT(*) FROM rehearsal_temporary_viewing_anomaly_origin WHERE trip_id=? AND listing_id=82 AND company_id=50",Integer.class,aT));
            System.out.println("SIGNED_EXACT_ANOMALY_FORMAL_TEMPORARY_SOURCE_AND_MANAGER_PHYSICAL_COLD_OK");
            System.out.println("SIGNED_MONTH_CORRECTION_FORMAL_TEMPORARY_PENDING_ZERO_REPORT_FEEDBACK_GUARD_COLD_OK");
            // 旧报告、历史确切版本与封存后同一事件说明必须保持不变。
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",ownMaterial+"?revision=1","",21,broker,ownReadWrite))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.materialRevision").value(1))
                    .andExpect(jsonPath("$.data.caseInfo.revision").value(2)).andExpect(jsonPath("$.data.canResubmit").value(false))
                    .andExpect(jsonPath("$.data.canAnnotate").value(false)).andExpect(jsonPath("$.data.material.items[0].concerns").value("原说明"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath+"/versions?limit=1","",21,broker,summary))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].version").value(5)).andExpect(jsonPath("$.data.nextBefore").value("5"));
            String notePath=base+"/"+id+"/problem-notes";
            String noteBody="{\"requestId\":\"history-note-one\",\"expectedRevision\":2,\"listingId\":77,\"reason\":\"封存问题说明\"}";
            String firstNote=mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",notePath,noteBody,21,broker,ownReadWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertEquals(json.readTree(firstNote).path("data"),json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",notePath,noteBody,21,broker,ownReadWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",notePath,noteBody.replace("封存问题说明","不同说明"),21,broker,ownReadWrite)).andExpect(status().isConflict());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",notePath,noteBody,30,manager,review)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",ownMaterial,"",21,broker,ownReadWrite)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.problemNotes.length()").value(1)).andExpect(jsonPath("$.data.caseInfo.revision").value(2));
            assertEquals(latest,report(mvc,gateway,json,versions+"latest",21,broker,summary));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_effective_time WHERE source_kind='HISTORY'",Integer.class));
            // 历史异常必须提供原因，审批封存后只增加异常数。
            var anomalyHistory=json.createObjectNode().put("requestId","history-anomaly-review").put("expectedRevision",0)
                    .put("buyerKind","FORMAL").put("buyerRef","9").put("actualConfirmed",true);
            anomalyHistory.putArray("items").addObject().put("inquiryId",112).put("occurredMs",when+500).put("rating",4)
                    .put("anomalyReason","真实历史签约次日异常");
            String ah=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,anomalyHistory.toString(),21,broker,submit))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase+"/FORMAL/"+ah+"/78","",32,other,readGrant))
                    .andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/"+ah+"/review-material","",30,manager,review)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.material.items[0].rating").value(4)).andExpect(jsonPath("$.data.material.items[0].businessCountEligible").value(false));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+ah+"/decision",approve.replace("approve-2","history-anomaly-approve").replace("\"expectedRevision\":2","\"expectedRevision\":1"),30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleTrips").value(4)).andExpect(jsonPath("$.data.eligibleListings").value(4))
                    .andExpect(jsonPath("$.data.anomalyListings").value(2));
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase+"/FORMAL/"+ah+"/78","",32,other,readGrant))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.historyCaseId").value(ah))
                    .andExpect(jsonPath("$.data.anomalyReason").value("真实历史签约次日异常"));
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase,"",32,other,readGrant))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(3));
            assertEquals(v1,report(mvc,gateway,json,versions+"1",21,broker,summary));
            // 20套是当前普通行程的上限，历史整单必须与它一致，不能沿用旧隔离10套。
            var big=json.createObjectNode().put("requestId","history-twenty").put("expectedRevision",0).put("buyerKind","TEMPORARY")
                    .put("buyerRef",temp).put("actualConfirmed",true);
            var twenty=big.putArray("items");
            for(int i=0;i<20;i++)twenty.addObject().put("listingId",900+i).put("listingVersion",4).put("occurredMs",when+1200+i);
            String largeId=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,big.toString(),21,broker,
                    List.of(ViewingHistoryReviewProof.SUBMIT,CustomerTemporaryBuyerService.READ,"listing.read"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/"+largeId+"/review-material","",30,manager,review)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.material.items.length()").value(20));
            // 真实普通入口整单20套，改月使用每套现行精确版本，仍保留原版4及原发生月回执。
            var batch=json.createObjectNode().put("requestId","ordinary-twenty-before-move");
            var batchItems=batch.putArray("items");
            for(int i=0;i<20;i++)batchItems.addObject().put("listingId",1000+i).put("expectedListingVersion",4)
                    .put("occurredAt",Instant.ofEpochMilli(originalWhen).toString()).put("rating",3);
            String sourceTrip=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",originalTemp,batch.toString(),21,broker,tempWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/tripId").asText();
            long batchRecorded=jdbc.queryForObject("SELECT recorded_ms FROM customer_temporary_actual_viewing_trip WHERE trip_id=?",Long.class,sourceTrip);
            var batchMove=json.createObjectNode().put("requestId","move-entire-twenty").put("expectedRevision",0).put("buyerKind","TEMPORARY")
                    .put("buyerRef",temp).put("actualConfirmed",true).put("sourceTripId",sourceTrip).put("sourceRecordedMs",batchRecorded)
                    .put("correctionReason","整趟日期确实录错");
            var dst=batchMove.putArray("items");
            for(int i=0;i<20;i++)dst.addObject().put("listingId",1000+i).put("listingVersion",5).put("occurredMs",when+2200+i);
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentMonth,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(20));
            String batchCase=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,batchMove.toString(),21,broker,tempWrite))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentMonth,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleListings").value(0));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/"+batchCase+"/review-material","",30,manager,review)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.material.items.length()").value(20)).andExpect(jsonPath("$.data.material.items[0].rating").value(3))
                    .andExpect(jsonPath("$.data.material.items[0].version").value("5"));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",originalTemp+"/"+sourceTrip,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.historyCaseId").value(batchCase)).andExpect(jsonPath("$.data.historyState").value("PENDING"));
            String approveTwenty=approve.replace("approve-2","history-twenty-approve").replace("\"expectedRevision\":2","\"expectedRevision\":1");
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+batchCase+"/decision",approveTwenty,30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            assertEquals(20,jdbc.queryForObject("SELECT COUNT(*) FROM customer_temporary_actual_viewing_item WHERE trip_id=? AND verified_listing_version=4",Integer.class,sourceTrip));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",monthPath,"",21,broker,summary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.eligibleTrips").value(5)).andExpect(jsonPath("$.data.eligibleListings").value(24))
                    .andExpect(jsonPath("$.data.anomalyListings").value(2));
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+batchCase+"/decision",approveTwenty,30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            assertEquals(20,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item WHERE case_id=?",Integer.class,batchCase));
            // 同月更正读取现行发生时间及理由、原实看仍不改；跨月待审/退回不冒称有效，封存后仍用原行程键。
            long fixedWhen=originalWhen-1;
            String anomalyLifecycle=originalFormal+"/"+aF+"/items/78/lifecycle/v1";
            var fixAnomaly=json.createObjectNode().put("requestId","anomaly-time-fix").put("expectedVersion",0)
                    .put("occurredAt",Instant.ofEpochMilli(fixedWhen).toString()).put("reason","原记录事实日期复核").put("anomalyReason","修订后的异常说明");
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",anomalyLifecycle+"/time-correction",fixAnomaly.toString(),21,broker,lifecycleWrite))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1));
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gates.get(0),"",32,other,readGrant))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.occurredMs").value(fixedWhen))
                    .andExpect(jsonPath("$.data.anomalyReason").value("修订后的异常说明"));
            long anomalyRecorded=jdbc.queryForObject("SELECT recorded_ms FROM customer_actual_viewing_trip WHERE trip_id=?",Long.class,aF);
            var moveAnomaly=json.createObjectNode().put("requestId","move-exact-anomaly").put("expectedRevision",0).put("buyerKind","FORMAL")
                    .put("buyerRef","9").put("actualConfirmed",true).put("sourceTripId",aF).put("sourceRecordedMs",anomalyRecorded).put("correctionReason","复核实际发生月份");
            moveAnomaly.putArray("items").addObject().put("inquiryId",112).put("occurredMs",when+7770).put("anomalyReason","跨月修订异常原因");
            String anomalyCase=json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,moveAnomaly.toString(),21,broker,submit))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gates.get(0),"",32,other,readGrant)).andExpect(status().isForbidden());
            mvc.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+anomalyCase+"/decision",
                    approve.replace("approve-2","move-anomaly-approved").replace("\"expectedRevision\":2","\"expectedRevision\":1"),30,manager,review))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",gates.get(0),"",32,other,readGrant))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.historyCaseId").value(anomalyCase))
                    .andExpect(jsonPath("$.data.occurredMs").value(when+7770)).andExpect(jsonPath("$.data.anomalyReason").value("跨月修订异常原因"));
            liveMvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",aBase,"",32,other,readGrant))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(3));
            System.out.println("SIGNED_LIVE_MANAGER_ANOMALIES_EXACT_FORMAL_TEMPORARY_EFFECTIVE_HISTORY_OK");
            System.out.println("HISTORY_CURRENT_QUEUE_EXACT_MATERIAL_20_ITEMS_PROBLEM_NOTE_ANOMALY_REPORT_OK");
            if(!nativeMysql && Boolean.getBoolean("salesRelistMonthNativeRehearsal"))
                nativeCombinedMonth(closedFiles,jdbc,gateway,json,client,formal,tx);
        } finally {
            if(!nativeMysql) new JdbcTemplate(db).execute("SHUTDOWN"); // 原生显式冷启不变，H2 也真实关闭持久文件。
        }
    }

    /** 同一真实房源：上月原批准次日异常、上月停挂牌间隙、当月真正复挂牌后历史补登、原月唯一报告刷新。 */
    private static void nativeCombinedMonth(Path dir,JdbcTemplate jdbc,java.security.KeyPair gateway,ObjectMapper json,
            ViewingHistoryAuthorityClient client,ListingActualViewingClient formal,JdbcTransactionManager tx) throws Exception {
        Path work=Files.createDirectory(dir.resolve("native-relisted-month"));
        String secret="synthetic-only-viewing-relisted-month-key",buyer=java.util.UUID.randomUUID().toString();
        var broker=Map.of("COMPANY",50L,"ORG_STORE",882L,"STORE",1882L,"BROKER",41L);
        var manager=Map.of("COMPANY",50L,"ORG_STORE",882L,"STORE",1882L);
        var review=List.of(ViewingHistoryReviewProof.REVIEW);
        var write=List.of(ViewingHistoryReviewProof.SUBMIT,CustomerTemporaryBuyerService.READ,"listing.read");
        var read=List.of(CustomerActualViewingService.READ,CustomerTemporaryBuyerService.READ);
        String base=ViewingHistoryReviewProof.BASE,currentPath="/customers/actual-viewing-summary/mine/current-month/v1";
        try(var provider=ActualViewingDubboRehearsal.startDirect(work,gateway,secret)){
            var real=new ListingDirectActualViewingClient("customer-read-current",secret);
            ReflectionTestUtils.setField(real,"listings",provider.rpc());
            var history=new ViewingHistoryReviewService(jdbc,client,formal,real,tx,json);
            var months=new CustomerOwnViewingMonthService(jdbc);months.enableIsolatedHistory(history);
            var precheck=new CustomerTemporaryActualViewingService(jdbc,real,tx,new ViewingRegistrationMonthPolicy());
            var actual=MockMvcBuilders.standaloneSetup(new ViewingHistoryReviewController(history,months),
                new com.bkanent.customer.controller.CustomerOwnViewingMonthController(months),
                new com.bkanent.customer.controller.CustomerTemporaryActualViewingController(precheck))
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new AuthzIngressFilter("/customers","customer-service",AuthzContract.MAX_BODY_BYTES,
                        Map.of("f",ServiceIdentityCrypto.encodePublicKey(gateway.getPublic())))).build();
            long approved=provider.step("approve-prior-month-history","prior-approved");
            long oldAt=approved+24L*60*60*1000;
            String oldMonth=ViewingHistoryReviewProof.month(oldAt).toString();
            assertEquals(YearMonth.now(ZoneId.of("Asia/Shanghai")).minusMonths(1).toString(),oldMonth);
            jdbc.update("INSERT INTO customer_temporary_buyer_owner(buyer_ref,owner_user_id,broker_id,verified_ms) VALUES(?,123,41,?)",buyer,approved-10000);
            // 冷启动只允许无副作用的现行签名预检预热一次；不延长真实1500ms超时、不重发写操作。
            String precheckPath="/customers/temporary-buyers/"+buyer+"/actual-viewings/anomaly-precheck";
            String precheckBody=json.createObjectNode().put("listingId",11).put("expectedListingVersion",5)
                .put("occurredAt",Instant.ofEpochMilli(oldAt).toString()).toString();
            var preliminary=json.readTree(actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",precheckPath,precheckBody,123,broker,write))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
            if("UNDETERMINED".equals(preliminary.path("reasonStatus").asText())){
                System.out.println("RELISTED_GAP_MONTH_COLD_PRECHECK_UNDETERMINED_RECHECK_ONCE");
                preliminary=json.readTree(actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",precheckPath,precheckBody,123,broker,write))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
            }
            assertEquals("AFTER_SIGNING_APPROVAL_DAY_ANOMALY",preliminary.path("timeBasis").asText());
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_case WHERE broker_actor=123",Integer.class));
            var original=json.createObjectNode().put("requestId","native-month-original").put("expectedRevision",0)
                .put("buyerKind","TEMPORARY").put("buyerRef",buyer).put("actualConfirmed",true);
            original.putArray("items").addObject().put("listingId",11).put("listingVersion",5).put("occurredMs",oldAt)
                .put("anomalyReason","合成原批准次日异常");
            String oldCase=json.readTree(actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,original.toString(),123,broker,write))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            String originalDecision="{\"requestId\":\"native-month-old-ok\",\"expectedRevision\":1,\"action\":\"APPROVE\"}";
            actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+oldCase+"/decision",originalDecision,30,manager,review))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            String monthPath=base+"/mine/months/"+oldMonth,versions=monthPath+"/versions/";
            var prior=report(actual,gateway,json,versions+"latest",123,broker,read);
            int version=prior.path("version").asInt();
            assertEquals(0,prior.at("/summary/eligibleListings").asInt());
            assertEquals(1,prior.at("/summary/anomalyListings").asInt());
            String originalMaterial=jdbc.queryForObject("SELECT material FROM customer_viewing_history_revision WHERE case_id=? AND revision_no=1",
                String.class,oldCase);
            long ended=provider.step("terminate-prior-month-history","prior-ended"),gapAt=ended+3600000;
            var gap=json.createObjectNode().put("requestId","native-month-gap").put("expectedRevision",0)
                .put("buyerKind","TEMPORARY").put("buyerRef",buyer).put("actualConfirmed",true);
            gap.putArray("items").addObject().put("listingId",11).put("listingVersion",5).put("occurredMs",gapAt);
            actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,gap.toString(),123,broker,write))
                .andExpect(status().isConflict());
            assertEquals(prior,report(actual,gateway,json,versions+"latest",123,broker,read));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_case WHERE broker_actor=123",Integer.class));
            assertEquals(7,provider.step("relist","relisted"));
            ((com.fasterxml.jackson.databind.node.ObjectNode)gap.at("/items/0")).put("listingVersion",7);
            String newCase=json.readTree(actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base,gap.toString(),123,broker,write))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("PENDING")).andReturn().getResponse().getContentAsString()).at("/data/caseId").asText();
            assertEquals(prior,report(actual,gateway,json,versions+"latest",123,broker,read));
            actual.perform(CustomerSignedHttpFixture.signed(gateway,"GET",base+"/"+newCase+"/review-material","",30,manager,review))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.material.items[0].timeBasis").value("RELISTED_GAP_VIEWING"))
                .andExpect(jsonPath("$.data.material.items[0].occurred").value(gapAt))
                .andExpect(jsonPath("$.data.material.items[0].attributedStore").value("881"));
            actual.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentPath,"",123,broker,read))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.eligibleListings").value(0))
                .andExpect(jsonPath("$.data.anomalyListings").value(0));
            String decision="{\"requestId\":\"native-month-gap-ok\",\"expectedRevision\":1,\"action\":\"APPROVE\"}";
            actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+newCase+"/decision",decision,30,manager,review))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            var after=report(actual,gateway,json,versions+"latest",123,broker,read);
            assertEquals(version+1,after.path("version").asInt());
            assertEquals(1,after.at("/summary/eligibleTrips").asInt());
            assertEquals(1,after.at("/summary/eligibleListings").asInt());
            assertEquals(1,after.at("/summary/anomalyListings").asInt());
            assertEquals(prior,report(actual,gateway,json,versions+version,123,broker,read));
            actual.perform(CustomerSignedHttpFixture.signed(gateway,"POST",base+"/"+newCase+"/decision",decision,30,manager,review))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("SEALED"));
            assertEquals(after,report(actual,gateway,json,versions+"latest",123,broker,read));
            actual.perform(CustomerSignedHttpFixture.signed(gateway,"GET",currentPath,"",123,broker,read))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.eligibleListings").value(0))
                .andExpect(jsonPath("$.data.anomalyListings").value(0));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item WHERE case_id=? AND listing_id=11 AND occurred_ms=? AND occurred_store_org=881 AND counted_day_class='RELISTED_GAP_VIEWING'",Integer.class,newCase,gapAt));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_history_sealed_item WHERE case_id=? AND listing_id=11 AND occurred_ms=? AND counted_day_class='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'",Integer.class,oldCase,oldAt));
            assertEquals(originalMaterial,jdbc.queryForObject("SELECT material FROM customer_viewing_history_revision WHERE case_id=? AND revision_no=1",String.class,oldCase));
            provider.stop();
        }
        System.out.println("RELISTED_GAP_REAL_NATIVE_PRIOR_MONTH_REPORT_ONLY_ONCE_OK");
    }

    private static com.fasterxml.jackson.databind.JsonNode report(org.springframework.test.web.servlet.MockMvc mvc,
            java.security.KeyPair gateway,ObjectMapper json,String path,long actor,Map<String,Long> identities,List<String> scopes) throws Exception {
        return json.readTree(mvc.perform(CustomerSignedHttpFixture.signed(gateway,"GET",path,"",actor,identities,scopes))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andReturn().getResponse().getContentAsString()).path("data");
    }
}
