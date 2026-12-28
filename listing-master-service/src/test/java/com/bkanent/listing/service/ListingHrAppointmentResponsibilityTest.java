package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.controller.ListingAppointmentLifecycleController;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingHrAppointmentResponsibilityTest {
    @Test void actualFormalAppointmentCurrentAndCancelRequireAllCaseAndExistingListingRights() throws Exception {
        var db=new EmbeddedDatabaseBuilder().setName("hr-listing-"+UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,version BIGINT,status VARCHAR(20),deleted INT)");
            jdbc.execute("CREATE TABLE listing_viewing_appointment(appointment_id VARCHAR(36) PRIMARY KEY,listing_id BIGINT,listing_version BIGINT,inquiry_id BIGINT,buyer_id BIGINT,actor_user_id BIGINT,broker_id BIGINT,request_id VARCHAR(96),request_hash BINARY(32),planned_ms BIGINT,created_ms BIGINT,status VARCHAR(20))");
            jdbc.execute("CREATE TABLE listing_viewing_appointment_day_store_origin(appointment_id VARCHAR(36) PRIMARY KEY,actor_user_id BIGINT,broker_id BIGINT,listing_id BIGINT,listing_version BIGINT,inquiry_id BIGINT,planned_ms BIGINT,command_id VARCHAR(96),current_store_org_id BIGINT,current_store_business_id BIGINT,attributed_store_org_id BIGINT,company_id BIGINT,verified_at_epoch BIGINT,command_digest VARCHAR(64),customer_evidence_digest VARCHAR(64),operation_digest VARCHAR(64),receipt_digest VARCHAR(64))");
            jdbc.execute("CREATE TABLE listing_registration_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT,store_org_id BIGINT,store_business_id BIGINT,listing_version BIGINT,verified_at_epoch BIGINT,receipt_digest VARCHAR(64))");
            jdbc.execute("CREATE TABLE listing_signing_primary_hold(listing_id BIGINT,hold_id VARCHAR(36),signing_id VARCHAR(36))");
            jdbc.execute("CREATE TABLE listing_signing_registration(signing_id VARCHAR(36),initial_hold_id VARCHAR(36),status VARCHAR(24))");
            jdbc.execute("CREATE TABLE listing_signing_appointment_cancellation(source_type VARCHAR(16),appointment_id VARCHAR(36),listing_id BIGINT,appointment_actor_user_id BIGINT,broker_id BIGINT,cancelled_ms BIGINT)");
            for (var f:List.of("../sql/migrations/20261209_listing_appointment_cancellation.sql","../scripts/verification/fixtures/listing-hr-appointment-responsibility.sql","../scripts/verification/fixtures/listing-hr-effect-membership.sql")) {
                String ddl=Files.readString(Path.of(f)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                        .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","")
                        .replaceAll("(?m)^\\s*UNIQUE KEY \\w+", "    UNIQUE");
                for(String statement:ddl.split(";\\s*\\n")) if(!statement.isBlank()) jdbc.execute(statement);
            }
            var keys=KeyPairGenerator.getInstance("Ed25519"); var marketing=keys.generateKeyPair(); var auth=keys.generateKeyPair(); var listing=keys.generateKeyPair();
            var store=881L; long now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toEpochMilli();
            var clock=Clock.fixed(Instant.ofEpochMilli(now),ZoneOffset.UTC); long sec=clock.instant().getEpochSecond();
            var ap=UUID.randomUUID(); String req="formal-fixture"; var bytes=new byte[32];
            jdbc.update("INSERT INTO listing_info VALUES (11,123,41,5,'ON_SALE',0)");
            jdbc.update("INSERT INTO listing_viewing_appointment VALUES (?,?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",ap.toString(),11,5,18,19,123,41,req,bytes,now+600_000,now-120_000);
            jdbc.update("INSERT INTO listing_viewing_appointment_day_store_origin VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",ap.toString(),123,41,11,5,18,now+600_000,
                    req,881,1881,882,50,sec,"0".repeat(64),"1".repeat(64),"2".repeat(64),"3".repeat(64));
            jdbc.update("INSERT INTO listing_registration_store_origin VALUES(11,50,881,1881,0,?,?)",sec,"4".repeat(64));
            var marketPin=new Pin("marketing-hr",marketing.getPublic()); var authPin=new Pin("listing-auth",auth.getPublic());
            var visible=new AtomicBoolean(false);
            var authoritative=new java.util.concurrent.atomic.AtomicReference<String>();
            HrHandoffEffectiveVisibilityRpc visibility=q->{
                q.verify(new Pin("listing-hr",listing.getPublic()),clock.instant());
                if (!visible.get() || !Objects.equals(authoritative.get(),q.receipt())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),marketPin.id(),marketing.getPrivate());
            };
            var scope=new ListingHrAppointmentResponsibility(jdbc,marketPin,authPin,50,"listing-hr",listing.getPrivate(),visibility,clock);
            var service=new ListingAppointmentLifecycleService(jdbc,new DataSourceTransactionManager(db)); service.bindHrAppointmentResponsibility(scope);
            var mvc=MockMvcBuilders.standaloneSetup(new ListingAppointmentLifecycleController(service)).setControllerAdvice(new AuthzRestExceptionHandler()).build();
            var c=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,123,124,"5".repeat(64)); var t=new Target(c,store,1,"6".repeat(64));
            var saved=scope.source(t,11,ap); assertNotNull(saved);
            assertNull(scope.source(new Target(c,882,1,t.manifestDigest()),11,ap)); // 归属日店不是办理原店。
            String path="/listings/11/viewing-appointments/"+ap;
            invoke(mvc,auth,123,41,881,path,null,false,200);
            var prepared=scope.execute(order(t,ap,saved.version(),null,seal(auth,t,Action.INDEPENDENT_REVIEW,sec),marketing,sec));
            invoke(mvc,auth,123,41,881,path,null,false,200);
            invoke(mvc,auth,123,41,881,path,"original-before-effect",false,409);
            var activated=order(t,ap,saved.version(),prepared,seal(auth,t,Action.ACTIVATE,sec),marketing,sec);
            var local=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(db));
            local.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
            var formal=ListingAppointmentLifecycleService.Source.FORMAL;
            local.executeWithoutResult(status->{
                assertEquals(11L,jdbc.queryForObject("SELECT id FROM listing_info WHERE id=11 FOR UPDATE",Long.class));
                new ListingHrEffectMembership(jdbc).recordPrepared(t,"a".repeat(64),"b".repeat(64),List.of(
                        new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.APPOINTMENT,11,ap,prepared)));
                assertThrows(AuthzException.class,()->scope.requireSigningDispositionOpen(formal,11,now));
                assertDoesNotThrow(()->scope.requireSigningDispositionOpen(formal,11,now+700_000));
                assertDoesNotThrow(()->scope.requireSigningDispositionOpen(formal,12,now));
            });
            local.executeWithoutResult(status->{
                String effect=scope.persistVerified(activated);
                var m=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.APPOINTMENT,11,ap,effect);
                var membership=new ListingHrEffectMembership(jdbc);
                String combined=membership.record(t,"a".repeat(64),List.of(m));
                assertNotEquals(effect,combined);
                assertEquals(combined,membership.record(t,"a".repeat(64),List.of(m)));
                authoritative.set(combined);
            });
            assertEquals(scope.execute(activated),scope.execute(activated));
            invoke(mvc,auth,124,42,881,path,"new-before-complete",true,409);
            local.executeWithoutResult(status->assertThrows(AuthzException.class,()->scope.requireSigningDispositionOpen(formal,11,now)));
            visible.set(true);
            local.executeWithoutResult(status->assertDoesNotThrow(()->scope.requireSigningDispositionOpen(formal,11,now)));
            invoke(mvc,auth,123,41,881,path,null,false,403);
            invoke(mvc,auth,124,42,882,path,null,true,403);
            invoke(mvc,auth,124,42,881,path,null,false,403); // 此试验没有给接手人房源本身额外读权。
            invoke(mvc,auth,124,42,881,path,"actual-successor",true,200);
            invoke(mvc,auth,124,42,881,path,"actual-successor",true,200);
            invoke(mvc,auth,124,42,881,path,null,true,200);
            assertEquals(123L,jdbc.queryForObject("SELECT actor_user_id FROM listing_viewing_appointment WHERE appointment_id=?",Long.class,ap.toString()));
            assertEquals(124L,jdbc.queryForObject("SELECT actor_user_id FROM listing_viewing_appointment_cancellation WHERE appointment_id=?",Long.class,ap.toString()));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_appointment_cancellation",Integer.class));
            System.out.println("HR_FORMAL_APPOINTMENT_REAL_SIGNED_HTTP_CANCELER_DISTINCT_FROM_ORIGINAL_FIXTURE_OK");
        } finally { db.shutdown(); }
    }
    @Test void exactSecondAppointmentMembershipDoesNotGrantOrdinaryListingRead() throws Exception {
        var db=new EmbeddedDatabaseBuilder().setName("hr-ap-successor-"+UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        try{
            var jdbc=new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,version BIGINT,status VARCHAR(20),deleted INT)");
            jdbc.execute("CREATE TABLE listing_viewing_appointment(appointment_id VARCHAR(36) PRIMARY KEY,listing_id BIGINT,listing_version BIGINT,inquiry_id BIGINT,buyer_id BIGINT,actor_user_id BIGINT,broker_id BIGINT,request_id VARCHAR(96),request_hash BINARY(32),planned_ms BIGINT,created_ms BIGINT,status VARCHAR(20))");
            jdbc.execute("CREATE TABLE listing_signing_appointment_cancellation(source_type VARCHAR(16),appointment_id VARCHAR(36),listing_id BIGINT,appointment_actor_user_id BIGINT,broker_id BIGINT,cancelled_ms BIGINT)");
            for(var f:List.of("../sql/migrations/20261209_listing_appointment_cancellation.sql","../scripts/verification/fixtures/listing-hr-appointment-responsibility.sql",
                    "../scripts/verification/fixtures/listing-hr-effect-membership.sql","../sql/migrations/20261223_listing_hr_successor_handler.sql")){
                var ddl=Files.readString(Path.of(f)).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","")
                    .replace(" ENGINE=InnoDB","").replaceAll("(?m)^\\s*UNIQUE KEY \\w+","    UNIQUE").replaceAll("(?m)^\\s*KEY \\w+\\([^\\n]+\\),\\s*","");
                for(String statement:ddl.split(";\\s*\\n"))if(!statement.isBlank())jdbc.execute(statement);
            }
            var gen=KeyPairGenerator.getInstance("Ed25519");var market=gen.generateKeyPair();var auth=gen.generateKeyPair();var listing=gen.generateKeyPair();
            var marketPin=new Pin("marketing-hr",market.getPublic());var clock=Clock.systemUTC();
            var complete=Set.of("b".repeat(64));var allVisible=new AtomicBoolean(false);
            HrHandoffEffectiveVisibilityRpc visibility=q->{
                q.verify(new Pin("listing-hr",listing.getPublic()),clock.instant());
                if(!complete.contains(q.receipt())&&!allVisible.get())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),marketPin.id(),market.getPrivate());
            };
            long now=clock.millis();var ap=UUID.randomUUID();var unrelated=UUID.randomUUID();var earlier=UUID.randomUUID();var current=UUID.randomUUID();
            jdbc.update("INSERT INTO listing_info VALUES(11,124,42,5,'ON_SALE',0)");
            jdbc.update("INSERT INTO listing_info VALUES(12,124,42,5,'ON_SALE',0)");
            for(var id:List.of(ap,unrelated))jdbc.update("INSERT INTO listing_viewing_appointment VALUES(?,?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",
                id.toString(),11,5,18,19,123,41,"appt-"+id,new byte[32],now+600000,now-120000);
            var kind=ListingHrEffectMembership.Kind.APPOINTMENT;
            String firstTarget="1".repeat(64),firstPrep="2".repeat(64),firstEffect="3".repeat(64);
            String nextTarget="4".repeat(64),nextPrep="5".repeat(64),nextEffect="6".repeat(64);
            jdbc.update("""
                INSERT INTO listing_hr_appointment_handler(appointment_id,listing_id,case_ref,version_no,target_digest,source_digest,
                  original_actor,original_broker,next_actor,next_broker,original_store,prepared_id,effect_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,ap.toString(),11,earlier.toString(),1,firstTarget,"7".repeat(64),123,41,124,42,881,firstPrep,firstEffect);
            jdbc.update("""
                INSERT INTO listing_hr_successor_handler(member_kind,stable_id,case_ref,version_no,target_digest,member_id,listing_id,original_actor,original_broker,original_store,
                  previous_effect,previous_actor,previous_broker,next_actor,next_broker,source_digest,prepared_id,effect_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,kind.name(),ap.toString(),current.toString(),1,nextTarget,ap.toString(),11,123,41,881,firstEffect,124,42,125,43,
                "8".repeat(64),nextPrep,nextEffect);
            for(int i=0;i<2;i++){
                var c=i==0?earlier:current;var t=i==0?firstTarget:nextTarget;var effect=i==0?firstEffect:nextEffect;var aggregate=(i==0?"b":"c").repeat(64);
                jdbc.update("INSERT INTO listing_hr_domain_effect(case_ref,version_no,target_digest,domain_effect) VALUES(?,?,?,?)",c.toString(),1,t,aggregate);
                jdbc.update("INSERT INTO listing_hr_domain_effect_item(domain_effect,member_key) VALUES(?,?)",aggregate,
                    new ListingHrEffectMembership.Member(kind,11,ap,effect).row());
            }
            var scope=new ListingHrAppointmentResponsibility(jdbc,marketPin,new Pin("listing-auth",auth.getPublic()),50,
                    "listing-hr",listing.getPrivate(),visibility,clock,true);
            var service=new ListingAppointmentLifecycleService(jdbc,new DataSourceTransactionManager(db));service.bindHrAppointmentResponsibility(scope);
            var mvc=MockMvcBuilders.standaloneSetup(new ListingAppointmentLifecycleController(service)).setControllerAdvice(new AuthzRestExceptionHandler()).build();
            String path="/listings/11/viewing-appointments/"+ap;
            // 这里造的是局部物理成员，实际四域生效仍由整案真实入口验证；无中央本案证明不得提前放行。
            invoke(mvc,auth,125,43,881,path,null,false,409);
            allVisible.set(true);
            invoke(mvc,auth,124,42,881,path,null,false,403);
            invoke(mvc,auth,125,43,882,path,null,false,403);
            invoke(mvc,auth,125,43,881,"/listings/11/viewing-appointments/"+unrelated,null,false,403);
            invoke(mvc,auth,125,43,881,"/listings/12/viewing-appointments/"+ap,null,false,403);
            invoke(mvc,auth,125,43,881,path,null,false,200);
            invoke(mvc,auth,125,43,881,path,"next-one",false,200);
            invoke(mvc,auth,125,43,881,path,"next-one",false,200);
            assertEquals(124L,jdbc.queryForObject("SELECT owner_user_id FROM listing_info WHERE id=11",Long.class));
            assertEquals(123L,jdbc.queryForObject("SELECT actor_user_id FROM listing_viewing_appointment WHERE appointment_id=?",Long.class,ap.toString()));
            assertEquals(firstEffect,jdbc.queryForObject("SELECT effect_id FROM listing_hr_appointment_handler WHERE case_ref=?",String.class,earlier.toString()));
            assertEquals(125L,jdbc.queryForObject("SELECT actor_user_id FROM listing_viewing_appointment_cancellation WHERE appointment_id=?",Long.class,ap.toString()));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation",Integer.class));
        }finally{db.shutdown();}
    }
    @Test void temporaryAppointmentUsesRealSignedCreationThenLocalPreparedAndCurrentCancel() throws Exception {
        var db=new EmbeddedDatabaseBuilder().setName("hr-temp-"+UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        try{
            var jdbc=new JdbcTemplate(db);var txm=new DataSourceTransactionManager(db);
            jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,version BIGINT,status VARCHAR(20),deleted INT)");
            jdbc.execute("CREATE TABLE listing_registration_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT,store_org_id BIGINT,store_business_id BIGINT,listing_version BIGINT,verified_at_epoch BIGINT,receipt_digest VARCHAR(64),actor_user_id BIGINT,broker_id BIGINT)");
            jdbc.execute("CREATE TABLE listing_signing_primary_hold(listing_id BIGINT,hold_id VARCHAR(36),signing_id VARCHAR(36))");
            jdbc.execute("CREATE TABLE listing_signing_registration(signing_id VARCHAR(36),draft_id VARCHAR(36),initial_hold_id VARCHAR(36),status VARCHAR(24),registration_revision BIGINT)");
            jdbc.execute("CREATE TABLE listing_signing_draft(draft_id VARCHAR(36),listing_id BIGINT)");
            jdbc.execute("CREATE TABLE listing_signing_approval(listing_id BIGINT,approval_id VARCHAR(36),signing_id VARCHAR(36),hold_id VARCHAR(36),revision_after BIGINT,approved_ms BIGINT)");
            // 此隔离预约演习没有历史成交；保留真实生产依赖表的全部查询字段，不能绕过作废围栏。
            jdbc.execute("CREATE TABLE listing_transfer_completion(listing_id BIGINT,completion_id VARCHAR(36),signing_id VARCHAR(36),approval_id VARCHAR(36),hold_id VARCHAR(36),signing_revision BIGINT)");
            jdbc.execute("CREATE TABLE listing_transfer_void_effect(confirmation_id VARCHAR(36),completion_id VARCHAR(36),listing_id BIGINT,signing_id VARCHAR(36),approval_id VARCHAR(36),released_hold_id VARCHAR(36),revision_before BIGINT,revision_after BIGINT,effected_ms BIGINT,status_record_id BIGINT)");
            jdbc.execute("CREATE TABLE listing_transfer_void_confirmation(confirmation_id VARCHAR(36),completion_id VARCHAR(36),reviewer_user_id BIGINT)");
            jdbc.execute("CREATE TABLE listing_status_record(id BIGINT,listing_id BIGINT,action VARCHAR(32),from_status VARCHAR(32),to_status VARCHAR(32),operator_user_id BIGINT,request_id VARCHAR(128))");
            jdbc.execute("CREATE TABLE listing_signing_appointment_cancellation(source_type VARCHAR(16),appointment_id VARCHAR(36),listing_id BIGINT,appointment_actor_user_id BIGINT,broker_id BIGINT,cancelled_ms BIGINT)");
            for(var file:List.of("../sql/migrations/20261209_listing_temporary_appointment.sql","../sql/migrations/20261209_listing_appointment_cancellation.sql",
                    "../scripts/verification/fixtures/listing-hr-temporary-appointment.sql","../scripts/verification/fixtures/listing-hr-effect-membership.sql")){
                var ddl=Files.readString(Path.of(file)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","")
                    .replaceAll("(?m)^\\s*UNIQUE KEY \\w+","    UNIQUE").replaceAll("(?m)^\\s*KEY \\w+\\([^\\n]+\\),\\s*","");
                for(String statement:ddl.split(";\\s*\\n"))if(!statement.isBlank())jdbc.execute(statement);
            }
            var keys=KeyPairGenerator.getInstance("Ed25519");var marketing=keys.generateKeyPair();var auth=keys.generateKeyPair();var listingKey=keys.generateKeyPair();
            var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);var clock=Clock.fixed(now,ZoneOffset.UTC);long sec=now.getEpochSecond();
            jdbc.update("INSERT INTO listing_info VALUES(11,123,41,5,'ON_SALE',0)");
            jdbc.update("INSERT INTO listing_registration_store_origin VALUES(11,50,881,1881,0,?,?,123,41)",sec,"4".repeat(64));
            var marketPin=new Pin("marketing-hr",marketing.getPublic());var authPin=new Pin("listing-auth",auth.getPublic());
            var receipt=new java.util.concurrent.atomic.AtomicReference<String>();var visible=new AtomicBoolean();
            HrHandoffEffectiveVisibilityRpc visibility=q->{
                q.verify(new Pin("listing-hr",listingKey.getPublic()),clock.instant());
                if(!visible.get()||!Objects.equals(receipt.get(),q.receipt()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),marketPin.id(),marketing.getPrivate());
            };
            String secret="temporary-appointment-test-only-synthetic-key";
            var client=new com.bkanent.listing.customer.ListingTemporaryAppointmentClient("qa-local",secret);
            com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService fixture=(req,envelope,original)->{
                String digest=com.bkanent.common.rag.RagCanonicalHash.requestHash(req);
                com.bkanent.common.rag.RagRequestSigner.verify(envelope,digest,"customer-service",com.bkanent.common.rag.RagOperation.READ,
                    req.requestId(),null,new com.bkanent.common.rag.RagSigningKey("qa-local","listing-master-service",null,
                        Set.of(com.bkanent.common.rag.RagOperation.READ),secret.getBytes(StandardCharsets.UTF_8)),Instant.now());
                assertEquals(AuthzCanonicalHash.signedResponseHash(original),req.authorizationEvidenceHash());
                assertEquals(11,req.listingId());
                assertEquals(5,req.expectedListingVersion());
                return new com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService.Proof(1,req.requestId(),digest,envelope.expiresAtEpochSecond());
            };
            org.springframework.test.util.ReflectionTestUtils.setField(client,"customers",fixture);
            var temp=new ListingTemporaryAppointmentService(jdbc,txm,client);
            var origin=new ListingHrTemporaryAppointmentOrigin(jdbc,50);temp.bindHrTemporaryAppointmentOrigin(origin);
            var h=new ListingHrAppointmentResponsibility(jdbc,marketPin,authPin,50,"listing-hr",listingKey.getPrivate(),visibility,clock);
            h.bindHrTemporaryAppointmentOrigin(origin);
            var lifecycle=new ListingAppointmentLifecycleService(jdbc,txm);lifecycle.bindHrAppointmentResponsibility(h);
            var mvc=MockMvcBuilders.standaloneSetup(new ListingAppointmentLifecycleController(lifecycle),
                  new com.bkanent.listing.controller.ListingTemporaryAppointmentController(temp)).setControllerAdvice(new AuthzRestExceptionHandler()).build();
            byte[] body=("{\"temporaryBuyerRef\":\""+UUID.randomUUID()+"\",\"expectedListingVersion\":5,"
                  +"\"plannedAt\":\""+now.plusSeconds(600)+"\",\"requestId\":\"hr-temp-from-real-entry\"}").getBytes(StandardCharsets.UTF_8);
            var ops=List.of(com.bkanent.common.rag.ListingTemporaryAppointmentRequest.LISTING_OPERATION,
                  com.bkanent.common.rag.ListingTemporaryAppointmentRequest.CUSTOMER_OPERATION,"listing.read");
            var path="/listings/11/temporary-viewing-appointments";
            var first=performSigned(mvc,auth,123,41,881,"POST",path,ops,body).andExpect(status().isOk()).andReturn();
            var json=new com.fasterxml.jackson.databind.ObjectMapper();
            var id=UUID.fromString(json.readTree(first.getResponse().getContentAsString()).at("/data/appointmentId").asText());
            performSigned(mvc,auth,123,41,881,"POST",path,ops,body).andExpect(status().isOk());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_hr_temporary_appointment_origin",Integer.class));
            var c=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,123,124,"5".repeat(64));
            var t=new Target(c,881,1,"6".repeat(64));
            var k=ListingAppointmentLifecycleService.Source.TEMPORARY;
            var frozen=h.source(t,k,11,id);assertNotNull(frozen);
            assertNull(h.source(new Target(c,882,1,t.manifestDigest()),k,11,id));
            var u=UUID.randomUUID();
            jdbc.update("""
                INSERT INTO listing_temporary_viewing_appointment(appointment_id,listing_id,listing_version,temporary_buyer_ref,actor_user_id,
                  broker_id,request_id,request_hash,planned_ms,created_ms,status)
                 SELECT ?,listing_id,listing_version,temporary_buyer_ref,actor_user_id,broker_id,'legacy-unknown',request_hash,planned_ms,created_ms,status
                 FROM listing_temporary_viewing_appointment WHERE appointment_id=?
                """,u.toString(),id.toString());
            assertNull(h.source(t,k,11,u));
            var prepare=typeOrder(t,k,id,frozen.version(),null,seal(auth,t,Action.INDEPENDENT_REVIEW,sec),marketing,sec);
            var prepared=h.execute(prepare);assertEquals(prepared,h.execute(prepare));
            invoke(mvc,auth,123,41,881,path+"/"+id,null,false,200);
            invoke(mvc,auth,123,41,881,path+"/"+id,"before-effective",false,409);
            var commit=typeOrder(t,k,id,frozen.version(),prepared,seal(auth,t,Action.ACTIVATE,sec),marketing,sec);
            var local=new org.springframework.transaction.support.TransactionTemplate(txm);
            local.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
            local.executeWithoutResult(x->{
                var e=h.persistVerified(commit);var m=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.TEMP_APPOINTMENT,11,id,e);
                receipt.set(new ListingHrEffectMembership(jdbc).record(t,"a".repeat(64),List.of(m)));
                assertNotEquals(e,receipt.get());
            });
            invoke(mvc,auth,124,42,881,path+"/"+id,"before-whole",true,409);
            visible.set(true);
            invoke(mvc,auth,124,42,882,path+"/"+id,null,true,403);
            invoke(mvc,auth,124,42,881,path+"/"+id,null,false,403);
            invoke(mvc,auth,123,41,881,path+"/"+id,null,true,403);
            invoke(mvc,auth,124,42,881,path+"/"+u,null,true,403);
            invoke(mvc,auth,124,42,881,path+"/"+id,"actual-temp-successor",true,200);
            invoke(mvc,auth,124,42,881,path+"/"+id,"actual-temp-successor",true,200);
            jdbc.queryForList("SELECT actor_user_id FROM listing_temporary_viewing_appointment WHERE appointment_id=?",Long.class,id.toString()).forEach(a->assertEquals(123L,a));
            assertEquals(124L,jdbc.queryForObject("SELECT actor_user_id FROM listing_viewing_appointment_cancellation WHERE appointment_id=? AND source_type='TEMPORARY'",Long.class,id.toString()));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation",Integer.class));
            System.out.println("HR_LISTING_REAL_SIGNED_TEMPORARY_ORIGIN_PREPARED_CURRENT_CANCEL_ORIGINAL_HISTORY_OK");
        }finally{db.shutdown();}
    }
    private static ListingHrAppointmentResponsibility.Order typeOrder(Target t,ListingAppointmentLifecycleService.Source k,UUID id,
            String source,String prepared,UserSeal auth,KeyPair marketing,long now){
        var o=new ListingHrAppointmentResponsibility.Order(t,11,id,source,prepared,auth,UUID.randomUUID(),now,now+7,"marketing-hr",null,k);
        return new ListingHrAppointmentResponsibility.Order(t,11,id,source,prepared,auth,o.nonce(),now,now+7,o.keyId(),sign(o.purpose(),o.bytes(),marketing.getPrivate()),k);
    }

    private static void invoke(MockMvc mvc,KeyPair issuer,long actor,long broker,long store,String item,String cancel,boolean whole,int expected) throws Exception {
        String method=cancel==null?"GET":"POST",path=cancel==null?item:item+"/cancel";
        byte[] body=(cancel==null?"":"{\"requestId\":\""+cancel+"\",\"reason\":\"合成续办\"}").getBytes(StandardCharsets.UTF_8);
        var ops=List.of(whole?"listing.read.all":"listing.read",ListingAppointmentLifecycleService.READ,ListingAppointmentLifecycleService.CANCEL);
        performSigned(mvc,issuer,actor,broker,store,method,path,ops,body).andExpect(status().is(expected));
    }
    private static org.springframework.test.web.servlet.ResultActions performSigned(MockMvc mvc,KeyPair issuer,long actor,long broker,long store,
            String method,String path,List<String> ops,byte[] body) throws Exception {
        var ids=Map.of(AuthzContract.COMPANY_IDENTITY,50L,AuthzContract.ORG_STORE_IDENTITY,store,"BROKER",broker);
        long at=Instant.now().getEpochSecond(); byte[] random=new byte[32]; new SecureRandom().nextBytes(random);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(random),id=UUID.randomUUID().toString(),user=Long.toString(actor);
        var b=new RequestBinding("gateway","listing-master-service",method,path,path,List.of(),id,null,null,AuthzCanonicalHash.bodyHash(body),"7".repeat(64),nonce,at,at+20);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(user,1,1,false,ops,null,ids,AuthzContract.ALGORITHM,"listing-auth",null),issuer.getPrivate());
        var sh=AuthzCanonicalHash.snapshotHash(snap); String token="appointment-local-signed-fixture";
        var ctx=AuthzSignature.sign(new AuthorizationContext(user,1,1,sh,ops,"listing-master-service",id,null,null,b.policyDigest(),
                AuthzCanonicalHash.resolveRequestHash(token,b),nonce,at,at+20,at+25,ids,AuthzContract.ALGORITHM,"listing-auth",null),issuer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(user,1,1,AuthorizationStatus.ACTIVE,sh,at,at+20,nonce,AuthzContract.ALGORITHM,"listing-auth",null),issuer.getPrivate());
        try(var ignored=AuthzRequestScope.verifyAndOpen(new AuthzResponse(snap,ctx,fresh),b,token,"listing-master-service",method,path,null,body,
                Map.of("listing-auth",issuer.getPublic()),Instant.now())) {
            return "GET".equals(method)?mvc.perform(get(path)):mvc.perform(post(path).contentType("application/json").content(body));
        }
    }
    private static UserSeal seal(KeyPair auth,Target t,Action a,long now) {
        var u=new UserSeal(a,t.binding(),UUID.randomUUID(),107,42,"8".repeat(64),"9".repeat(64),now,now+8,"listing-auth",null);
        return new UserSeal(a,t.binding(),u.request(),107,42,u.originalRequestDigest(),u.previousStep(),now,now+8,u.keyId(),sign("bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),u.bytes(),auth.getPrivate()));
    }
    private static ListingHrAppointmentResponsibility.Order order(Target t,UUID appointment,String source,String prepared,UserSeal auth,KeyPair marketing,long now) {
        var o=new ListingHrAppointmentResponsibility.Order(t,11,appointment,source,prepared,auth,UUID.randomUUID(),now,now+7,"marketing-hr",null);
        return new ListingHrAppointmentResponsibility.Order(t,11,appointment,source,prepared,auth,o.nonce(),now,now+7,"marketing-hr",sign(o.purpose(),o.bytes(),marketing.getPrivate()));
    }
    private static String sign(String p,byte[] data,PrivateKey key) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(p,AuthzContract.ALGORITHM,data,key));
    }
}
