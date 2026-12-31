package com.bkanent.interview.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.common.authz.*;
import com.bkanent.common.interview.OwnerTradeInterview;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import com.bkanent.interview.config.InterviewRuntimeProperties;
import com.bkanent.interview.mapper.*;
import com.bkanent.interview.runtime.*;
import com.bkanent.interview.security.InterviewAuthorizationFilter;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public class OwnerTradeInterviewHttpTest {
    UUID signing=UUID.randomUUID(), completion=UUID.randomUUID(), attestation=UUID.randomUUID();
    final byte[] listingKey="synthetic-provider-interview-listing-01234567".getBytes(StandardCharsets.UTF_8),
            customerKey="synthetic-provider-interview-customer-01234567".getBytes(StandardCharsets.UTF_8);
    String keyId="owner-trade-test-auth"; final String token="synthetic-http-test-session";
    final List<String> ops=List.of("interview.initiate","interview.read","listing.transfer.evidence.write.own","customer.read");
    final ObjectMapper json=new ObjectMapper();
    KeyPair keys;
    JdbcTemplate jdbc;
    MockMvc mvc;
    InterviewAuthorizationService auth;
    InterviewAuthorizationProperties authorizationProperties;
    OwnerTradeInvitationService invitations;
    InterviewSessionStateMachine state;
    InterviewParticipantService participants;
    InterviewPrepService prep;
    InterviewSessionMapper sessionMapper;
    InterviewCaseMapper caseMapper;
    InterviewQuestionMapper questions;
    InterviewTradeBoundary boundary;
    volatile OwnerTradeInterview.Facts facts;
    volatile boolean ownerVerified=true,available=true,invalidProof=false;
    ListingBusinessSourceRpcService listing;
    CustomerProfileVerifyRpcService customer;
    InterviewOwnerTradeSourceClient source;
    @BeforeEach void setup() throws Exception {
        if(keys==null)keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ds=new DriverManagerDataSource("jdbc:h2:mem:owner-trade-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory"));
        String schema=Files.readString(root.resolve("sql/migrations/20260929_interview_subagent.sql"));
        for(var t:List.of("interview_case","interview_prep_card","interview_question","interview_session","interview_asset"))
            table(schema,t);
        jdbc.execute("ALTER TABLE interview_case ADD COLUMN created_by_user_id BIGINT");
        jdbc.execute("ALTER TABLE interview_session ADD COLUMN created_by_user_id BIGINT");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN raw_content LONGTEXT");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN content_hash CHAR(64)");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN content_revision INT NOT NULL DEFAULT 0");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN sanitization_revision INT NOT NULL DEFAULT 0");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN visibility VARCHAR(16) NOT NULL DEFAULT 'PRIVATE'");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN publication_revision INT NOT NULL DEFAULT 0");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN approved_by_user_id BIGINT");
        jdbc.execute("ALTER TABLE interview_asset ADD COLUMN published_at DATETIME");
        table(Files.readString(root.resolve("sql/migrations/20261026_interview_participant_authorization.sql")),"interview_participant");
        table(Files.readString(root.resolve("sql/migrations/20261026_interview_participant_ticket.sql")),"interview_participant_ticket");
        jdbc.execute("ALTER TABLE interview_participant_ticket ADD COLUMN revoked_by_user_id BIGINT");
        jdbc.execute("ALTER TABLE interview_participant_ticket ADD COLUMN revoked_by_permission_revision BIGINT");
        jdbc.execute("ALTER TABLE interview_participant_ticket ADD COLUMN revoked_operation VARCHAR(80)");
        table(Files.readString(root.resolve("sql/migrations/20261228_interview_owner_trade_binding.sql")),"interview_owner_trade_binding");
        String invitationSchema=Files.readString(root.resolve("sql/migrations/20261229_interview_owner_invitations.sql"));
        table(invitationSchema,"interview_owner_invitation");
        table(invitationSchema,"interview_owner_respond_lease");
        var config=new MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);
        var factory=new MybatisSqlSessionFactoryBean();factory.setConfiguration(config);factory.setDataSource(ds);
        var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();
        global.setDbConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig());
        global.setMetaObjectHandler(new com.bkanent.interview.config.InterviewMetaObjectHandler());
        factory.setGlobalConfig(global);
        var mapper=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        for(var m:List.of(InterviewCaseMapper.class,InterviewQuestionMapper.class,InterviewSessionMapper.class,
                InterviewPrepCardMapper.class,InterviewParticipantMapper.class,InterviewParticipantTicketMapper.class,InterviewAssetMapper.class))config.addMapper(m);
        sessionMapper=mapper.getMapper(InterviewSessionMapper.class);
        caseMapper=mapper.getMapper(InterviewCaseMapper.class);
        questions=mapper.getMapper(InterviewQuestionMapper.class);
        boundary=new InterviewTradeBoundary(caseMapper);
        participants=new InterviewParticipantService(mapper.getMapper(InterviewParticipantMapper.class));
        ReflectionTestUtils.setField(participants,"sessionMapper",sessionMapper);
        ReflectionTestUtils.setField(participants,"tradeBoundary",boundary);
        var properties=new InterviewAuthorizationProperties();properties.setEnabled(true);
        properties.setOwnerGuestEnabled(true);authorizationProperties=properties;
        properties.setAuthorityPublicKeys(Map.of(keyId,ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        auth=new InterviewAuthorizationService(properties,sessionMapper,participants);
        state=new InterviewSessionStateMachine(sessionMapper);
        ReflectionTestUtils.setField(auth,"tradeBoundary",boundary);
        ReflectionTestUtils.setField(state,"tradeBoundary",boundary);
        var runtime=new InterviewRuntimeProperties();
        prep=new InterviewPrepService(mapper.getMapper(InterviewCaseMapper.class),mapper.getMapper(InterviewPrepCardMapper.class),
                mapper.getMapper(InterviewQuestionMapper.class),sessionMapper,participants,auth,runtime,state);
        source=new InterviewOwnerTradeSourceClient(true,new String(listingKey,StandardCharsets.UTF_8),new String(customerKey,StandardCharsets.UTF_8));
        listing=mock(ListingBusinessSourceRpcService.class);customer=mock(CustomerProfileVerifyRpcService.class);
        ReflectionTestUtils.setField(source,"listing",listing);ReflectionTestUtils.setField(source,"customer",customer);
        facts=original(null);
        when(listing.ownerTradeInterview(any(),any(),any())).thenAnswer(call->{
            OwnerTradeInterview.TradeRequest req=call.getArgument(0); RagAuthEnvelope proof=call.getArgument(1); AuthzResponse signingAuth=call.getArgument(2);
            verifyRequest(req.hash(),req.requestId(),proof,signingAuth,"listing-master-service",listingKey);
            if(!available)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            if(!req.signingId().equals(signing)||!req.completionId().equals(completion)||req.listingId()!=11)
                throw new RagException(RagErrorCode.FORBIDDEN);
            return new OwnerTradeInterview.TradeReply(facts,
                    reply(proof,"listing-master-service",invalidProof?"d".repeat(64):facts.proofHash(req.hash()),listingKey));
        });
        when(customer.verifyOwnerTradeInterview(any(),any(),any())).thenAnswer(call->{
            OwnerTradeInterview.OwnerRequest req=call.getArgument(0);RagAuthEnvelope proof=call.getArgument(1); AuthzResponse signed=call.getArgument(2);
            verifyRequest(req.hash(),req.requestId(),proof,signed,"customer-service",customerKey);
            assertEquals(21,req.ownerProfileId());assertEquals(attestation.toString(),req.expectedAttestationId());
            assertEquals(5,req.expectedIdentityRevision());assertEquals(facts.sourceRef(),req.sourceRef());
            return new OwnerTradeInterview.OwnerReply(ownerVerified,reply(proof,"customer-service",OwnerTradeInterview.ownerProofHash(req.hash(),ownerVerified),customerKey));
        });
        var bindingStore=new OwnerTradeInterviewBindingStore(jdbc);
        var transactions=new JdbcTransactionManager(ds);
        var service=new OwnerTradeInterviewService(source,bindingStore,prep,auth,sessionMapper,runtime,properties,transactions);
        // 合成测试严格使用隔离投递模拟，不发送短信或访问外部网络。
        @SuppressWarnings("unchecked") org.springframework.beans.factory.ObjectProvider<OwnerTradeInvitationDelivery> delivery=mock(org.springframework.beans.factory.ObjectProvider.class);
        when(delivery.getIfAvailable()).thenReturn(new OwnerTradeInvitationSimulation());
        invitations=new OwnerTradeInvitationService(jdbc,bindingStore,source,auth,transactions,delivery,true);
        var controller=new InterviewController(mock(InterviewRuntimeService.class),state,sessionMapper,prep,
                mock(InterviewDirectorCommandMapper.class),mock(InterviewReportService.class),participants,properties,auth,
                new InterviewParticipantTicketService(mapper.getMapper(InterviewParticipantTicketMapper.class),properties,auth));
        var assetsController=new InterviewAssetController(new InterviewAssetService(mapper.getMapper(InterviewAssetMapper.class),
                caseMapper,sessionMapper,auth));
        mvc=MockMvcBuilders.standaloneSetup(new OwnerTradeInterviewController(service),new OwnerTradeInvitationController(invitations),controller,assetsController)
                .addFilters(new InterviewAuthorizationFilter(properties)).build();
    }
    private OwnerTradeInterview.Facts original(UUID voidId){
        Long vm=voidId==null?null:10000L;
        return new OwnerTradeInterview.Facts(11,signing,completion,21,attestation.toString(),5,101,9000,voidId,vm,
                OwnerTradeInterview.sourceRef(11,signing,completion,21,attestation.toString(),5,101,9000,"c".repeat(64),voidId,vm),
                voidId==null?OwnerTradeInterview.Outcome.SUCCESS:OwnerTradeInterview.Outcome.FAILURE);
    }
    private void table(String schema,String table){
        var m=Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS "+table+" \\((.*?)\\) ENGINE=InnoDB").matcher(schema);
        assertTrue(m.find(),table);
        jdbc.execute("CREATE TABLE "+table+" ("+m.group(1).replaceAll(",\\s*(?:UNIQUE )?KEY [^(]+\\(([^)]*)\\)",
                "").replaceAll(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ON UPDATE CURRENT_TIMESTAMP","")+")");
    }
    private void verifyRequest(String hash,String id,RagAuthEnvelope proof,AuthzResponse signed,String provider,byte[] secret){
        RagRequestSigner.verify(proof,hash,provider,RagOperation.READ,id,null,new RagSigningKey(InterviewOwnerTradeSourceClient.KEY,
                "interview-service",null,Set.of(RagOperation.READ),secret),Instant.now());
        assertEquals(signed.context().actorId(),proof.actorId());
        assertEquals("interview-service",signed.context().audience());
    }
    private RagAuthEnvelope reply(RagAuthEnvelope request,String provider,String hash,byte[] secret){
        return RagRequestSigner.sign(new RagAuthEnvelope(1,request.keyId(),"interview-service",provider,RagOperation.READ,
                request.requestId(),hash,RagActorMode.USER,request.actorId(),Instant.now().getEpochSecond(),request.expiresAtEpochSecond(),null,null),secret);
    }
    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signed(String method,String path,Map<String,?> body,String actor,List<String> privileges){
        try {
            var bytes=body==null?new byte[0]:json.writeValueAsBytes(body);
            String hash=AuthzCanonicalHash.bodyHash(bytes);long n=Instant.now().getEpochSecond();
            byte[] nonceBytes=new byte[32];new SecureRandom().nextBytes(nonceBytes);
            String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
            var bind=new RequestBinding("gateway","interview-service",method,path,path,List.of(),UUID.randomUUID().toString(),null,null,hash,hash,nonce,n,n+60);
            var ids=Map.of("BROKER",41L,"COMPANY",101L);
            var snap=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,1,false,privileges,null,ids,AuthzContract.ALGORITHM,keyId,null),keys.getPrivate());
            String ph=AuthzCanonicalHash.snapshotHash(snap);
            var ctx=AuthzSignature.sign(new AuthorizationContext(actor,1,0,ph,privileges,"interview-service",bind.requestId(),null,null,
                    hash,AuthzCanonicalHash.resolveRequestHash(token,bind),nonce,n,n+60,n+300,ids,AuthzContract.ALGORITHM,keyId,null),keys.getPrivate());
            var fresh=AuthzSignature.sign(new AuthzFreshness(actor,1,0,AuthorizationStatus.ACTIVE,ph,n,n+30,nonce,AuthzContract.ALGORITHM,keyId,null),keys.getPrivate());
            return (method.equals("GET")?get(path):method.equals("DELETE")?delete(path):post(path)).content(bytes).contentType("application/json")
                    .header("Authorization","Bearer "+token).header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snap,ctx,fresh)))
                    .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(bind));
        } catch(Exception e){throw new AssertionError(e);}
    }
    private Map<String,Object> exact(){
        return Map.of("listingId","11","signingId",signing.toString(),"completionId",completion.toString());
    }
    private Map<String,Object> open(String key,String expected){
        var request=new HashMap<>(exact());request.put("requestId",key);request.put("expectedSourceRef",expected);
        request.put("objective","合成原交易问题");request.put("referenceMinutes",30);return request;
    }
    JsonNode ok(String method,String path,Map<String,?> body,String actor,List<String> privileges) throws Exception {
        var result=mvc.perform(signed(method,path,body,actor,privileges)).andExpect(status().isOk());
        if(path.contains("/owner-trade")||path.endsWith("/credentials"))
            result.andExpect(header().string("Cache-Control",org.hamcrest.Matchers.containsString("no-store")));
        var response=result.andReturn().getResponse();
        var value=json.readTree(response.getContentAsString(StandardCharsets.UTF_8));assertTrue(value.path("success").asBoolean(),value.toString());
        return value.path("data");
    }
    @Test void signedOpeningIsAtomicAndReplaysTheOriginalAfterRealSourceOutcomeChanges() throws Exception {
        String e="/interviews/owner-trade/eligibility",o="/interviews/owner-trade/open";
        var initial=ok("POST",e,exact(),"123",ops);
        assertEquals("SUCCESS",initial.path("tradeOutcome").asText());
        assertFalse(initial.toString().contains(attestation.toString()));
        var body=open("one-owner-opening",initial.path("sourceRef").asText());
        var created=ok("POST",o,body,"123",ops);
        long id=created.path("sessionId").asLong();
        assertEquals("INVITATION_REQUIRED",created.at("/ownerTradeBinding/externalParticipation").asText());
        authorizationProperties.setOwnerGuestEnabled(false);
        assertEquals("UNAVAILABLE",ok("GET","/interviews/"+id+"/owner-trade",null,"123",ops).path("externalParticipation").asText());
        authorizationProperties.setOwnerGuestEnabled(true);
        assertEquals("DRAFT",jdbc.queryForObject("SELECT status FROM interview_session WHERE id=?",String.class,id));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM interview_participant WHERE relation='CREATE'",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM interview_participant WHERE relation='RESPOND'",Integer.class));
        assertFalse(participants.inviteRespondent(id,123L,21L));
        assertFalse(participants.confirmRespondent(id,21L));
        assertThrows(InterviewSessionStateMachine.IllegalTransitionException.class,()->state.transition(id,InterviewSessionStateMachine.IN_PROGRESS,InterviewSessionStateMachine.Actor.GOVERNANCE));
        assertEquals("won",jdbc.queryForObject("SELECT case_status FROM interview_case",String.class));
        assertEquals(created,ok("POST",o,body,"123",ops));
        facts=original(UUID.randomUUID());
        var replayed=ok("POST",o,body,"123",ops);
        assertEquals(id,replayed.path("sessionId").asLong());
        assertEquals("SUCCESS",replayed.at("/ownerTradeBinding/tradeOutcome").asText());
        assertEquals("FAILURE",replayed.at("/ownerTradeBinding/currentTradeOutcome").asText());
        var history=ok("GET","/interviews/"+id+"/owner-trade",null,"123",ops);
        assertEquals("SUCCESS",history.path("tradeOutcome").asText());
        assertEquals("FAILURE",history.path("currentTradeOutcome").asText());
        assertEquals(initial.path("sourceRef"),history.path("sourceRef"));
        assertNotEquals(history.path("currentSourceRef"),history.path("sourceRef"));
        mvc.perform(signed("GET","/interviews/"+id+"/owner-trade",null,"124",ops)).andExpect(status().isForbidden());
        mvc.perform(signed("POST",o,body,"123",List.of("customer.read","interview.initiate","interview.read"))).andExpect(status().isForbidden());
        mvc.perform(signed("POST",o,open("new-old-source",initial.path("sourceRef").asText()),"123",ops)).andExpect(status().isConflict());
        var failure=ok("POST",o,open("new-failure-source",facts.sourceRef()),"123",ops);
        assertTrue(failure.path("noSuccessPreset").asBoolean());
        available=false;
        assertEquals("UNKNOWN",ok("GET","/interviews/"+id+"/owner-trade",null,"123",ops).path("currentTradeOutcome").asText());
        mvc.perform(signed("POST",o,body,"123",ops)).andExpect(status().isServiceUnavailable());
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_trade_binding",Integer.class));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM interview_session",Integer.class));
    }
    private JsonNode monitor(long session) throws Exception {
        var issued=ok("POST","/interviews/"+session+"/credentials",Map.of("purpose","READ"),"123",ops);
        var result=mvc.perform(signed("GET","/interviews/"+session,null,"123",ops).header("X-Ticket",issued.path("credential").asText()))
                .andExpect(status().isOk()).andReturn().getResponse();
        var value=json.readTree(result.getContentAsString(StandardCharsets.UTF_8));assertTrue(value.path("success").asBoolean(),value.toString());
        return value.path("data");
    }
    @Test void legacyOrdinarySecondaryCannotGenerateNewBusinessButExistingHistoryAndOtherScenesRemain() throws Exception {
        Map<String,Object> generic=Map.of("scene","SECOND_HAND_PARTY","respondentRole","CUSTOMER","objective","合成旧开台",
                "caseStatus","won","referenceMinutes",30);
        mvc.perform(signed("POST","/interviews",generic,"123",ops)).andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false)).andExpect(jsonPath("$.code").value("INTERVIEW_OWNER_TRADE_REQUIRED"));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM interview_case",Integer.class));
        var wire=signed("POST","/interviews",generic,"123",ops).buildRequest(new org.springframework.mock.web.MockServletContext());
        try(var scope=InterviewAuthorizationScope.open(AuthzWireCodec.decodeResponse(wire.getHeader(AuthzTransportHeaders.RESPONSE_HEADER)))) {
            var tools=new com.bkanent.interview.tool.InterviewTools(prep,auth,sessionMapper,questions,mock(InterviewAssetMapper.class),
                    caseMapper,mock(InterviewDirectorCommandMapper.class),state,mock(InterviewReportService.class),mock(InterviewAssetService.class));
            assertThrows(IllegalArgumentException.class,()->tools.openInterviewCase("SECOND_HAND_PARTY","OWNER","合成",null,null,null,"won",30,null));
            var internal=tools.openInterviewCase("STORE_MANAGER","MANAGER","合成门店经营访谈",null,null,null,"active",30,null);
            assertEquals("T6",internal.get("outlineRoute"));
        }
        // 旧库的无绑定已存在场次是历史证据；保留原行，不通过新增操作把它变成正式案例。
        jdbc.update("INSERT INTO interview_case(id,scene,case_status,respondent_role,objective,creator_work_no,created_by_user_id) VALUES(81,'SECOND_HAND_PARTY','won','OWNER','合成旧记录','',123)");
        jdbc.update("INSERT INTO interview_session(id,case_id,mode,status,version,entry_source,creator_work_no,created_by_user_id) VALUES(82,81,'AI_LEAD','DRAFT',0,'FORM','',123)");
        participants.createSessionRelations(82L,123L,null);
        var monitor=monitor(82);
        assertTrue(monitor.path("legacyUnboundOwnerTrade").asBoolean());assertFalse(monitor.path("ownerTrade").asBoolean());
        var listed=ok("GET","/interviews",null,"123",ops);
        assertTrue(listed.get(0).path("legacyUnboundOwnerTrade").asBoolean());
        mvc.perform(signed("POST","/interviews/82/questions",Map.of("questions",List.of(Map.of("content","旧记录不可生成新题"))),"123",ops))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(false));
        assertFalse(participants.inviteRespondent(82L,123L,21L));
        mvc.perform(signed("POST","/interviews/82/credentials",Map.of("purpose","MANAGE"),"123",ops)).andExpect(status().isForbidden());
        // 原授权仍可撤旧票；撤销前后可独立读回，绝不能借撤票权限重新启动旧场次。
        var ticket=ok("POST","/interviews/82/credentials",Map.of("purpose","READ"),"123",ops);
        var revocation="/interviews/82/credentials/"+ticket.path("credentialId").asLong();
        assertTrue(ok("DELETE",revocation,null,"123",ops).path("revoked").asBoolean());
        mvc.perform(signed("GET","/interviews/82",null,"123",ops).header("X-Ticket",ticket.path("credential").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(false));
        String content="合成原公开历史",contentHash=InterviewAssetService.sha256(content);
        jdbc.update("""
            INSERT INTO interview_asset(id,case_id,source,title,content,snapshot_hash,archive_grade,content_hash,
              content_revision,sanitization_revision,visibility,publication_revision)
            VALUES(91,81,'UPLOAD','合成原稿',?,?,'L3',?,1,?,'PUBLISHED',1)
            """,content,contentHash,contentHash,com.bkanent.interview.engine.Sanitizer.VERSION);
        var writeOps=new ArrayList<>(ops);writeOps.add(InterviewAssetService.PUBLISH);
        // 同一旧资产，原权限只允许安全撤回，不允许新发布或让其他人撤回。
        mvc.perform(signed("POST","/interviews/assets/91/publish",Map.of(),"123",writeOps))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(false));
        mvc.perform(signed("POST","/interviews/assets/91/revoke-publication",Map.of(),"124",writeOps))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(false));
        assertEquals("PUBLISHED",jdbc.queryForObject("SELECT visibility FROM interview_asset WHERE id=91",String.class));
        assertEquals("PRIVATE",ok("POST","/interviews/assets/91/revoke-publication",Map.of(),"123",writeOps).path("visibility").asText());
        assertEquals("PRIVATE",jdbc.queryForObject("SELECT visibility FROM interview_asset WHERE id=91",String.class));
        assertEquals(content,jdbc.queryForObject("SELECT content FROM interview_asset WHERE id=91",String.class));
        mvc.perform(signed("POST","/interviews/assets/91/publish",Map.of(),"123",writeOps))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(false));
        assertThrows(InterviewSessionStateMachine.IllegalTransitionException.class,()->state.transition(82L,InterviewSessionStateMachine.QUESTIONS_CONFIRMED,InterviewSessionStateMachine.Actor.GOVERNANCE));
        assertEquals("DRAFT",jdbc.queryForObject("SELECT status FROM interview_session WHERE id=82",String.class));
        assertEquals("won",jdbc.queryForObject("SELECT case_status FROM interview_case WHERE id=81",String.class));
        var nonTrade=new HashMap<>(generic);
        nonTrade.put("scene","NEW_HOUSE_FIELD");nonTrade.put("respondentRole","CONSULTANT");nonTrade.put("caseStatus","active");
        var newCase=ok("POST","/interviews",nonTrade,"123",ops);
        var newMonitor=monitor(newCase.path("sessionId").asLong());
        assertFalse(newMonitor.path("legacyUnboundOwnerTrade").asBoolean());assertFalse(newMonitor.path("ownerTrade").asBoolean());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_trade_binding",Integer.class));
    }
    private JsonNode exchange(long session,String secret) throws Exception {
        var answer=mvc.perform(post("/interviews/external/owner-invitations/exchange")
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("sessionId",Long.toString(session),"exchangeRef",secret))))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control",org.hamcrest.Matchers.containsString("no-store")))
                .andReturn().getResponse();
        var receipt=json.readTree(answer.getContentAsString(StandardCharsets.UTF_8));
        assertTrue(receipt.path("success").asBoolean());return receipt.path("data");
    }
    private void denyExchange(long session,String secret) throws Exception {
        mvc.perform(post("/interviews/external/owner-invitations/exchange")
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("sessionId",Long.toString(session),"exchangeRef",secret))))
                .andExpect(status().is4xxClientError());
    }
    private JsonNode invite(long session,String key) throws Exception {
        String path="/interviews/"+session+"/owner-invitations";
        // 同号仅作为模拟投递目标，不进入已正式核实的主体身份。
        var first=ok("POST",path,Map.of("requestId",key,"phone","13800000000"),"123",ops);
        String secret=first.path("exchangeRef").asText();
        assertTrue(secret.matches("oi1_[A-Za-z0-9_-]{43}"));
        assertEquals("ACTIVE",first.path("status").asText());
        assertEquals("ISOLATED_SIMULATED",first.path("deliveryStatus").asText());
        assertTrue(first.has("independentIdentityVerified")&&!first.path("independentIdentityVerified").asBoolean());
        assertEquals(Long.toString(session),first.path("sessionId").asText());
        Instant.parse(first.path("expiresAt").asText());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_invitation WHERE session_id=? AND secret_hash=? AND subject_type='CUSTOMER_PROFILE'",Integer.class,session,AuthzCanonicalHash.bodyHash(secret.getBytes(StandardCharsets.UTF_8))));
        var history=ok("GET",path,null,"123",ops);
        assertTrue(history.isArray());assertEquals(1,history.size());
        assertFalse(history.toString().contains(secret));assertFalse(history.toString().contains("13800000000"));
        var replay=ok("POST",path,Map.of("requestId",key,"phone","13800000000"),"123",ops);
        assertEquals(first.path("invitationId"),replay.path("invitationId"));
        assertTrue(replay.path("exchangeRef").isMissingNode()||replay.path("exchangeRef").isNull());
        mvc.perform(signed("GET",path,null,"124",ops)).andExpect(status().isForbidden());
        return first;
    }
    private OwnerTradeInvitationService.RespondLease checkLease(long session,JsonNode invitation,JsonNode exchange){
        String credential=exchange.path("credential").asText();
        assertTrue(credential.matches("or1_[A-Za-z0-9_-]{43}"));
        assertEquals("RESPOND",exchange.path("purpose").asText());
        assertTrue(exchange.has("independentIdentityVerified")&&!exchange.path("independentIdentityVerified").asBoolean());
        assertEquals(invitation.path("participantId"),exchange.path("participantId"));
        Instant.parse(exchange.path("expiresAt").asText());
        var lease=invitations.validate(session,credential);assertTrue(invitations.isCurrent(lease));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_respond_lease WHERE session_id=? AND credential_hash=? AND purpose='RESPOND'",Integer.class,session,AuthzCanonicalHash.bodyHash(credential.getBytes(StandardCharsets.UTF_8))));
        return lease;
    }
    /**
     * 独立脚本启动，加载真实 Listing 与 Customer 隔离 H2 原服务夹具，用实际 Dubbo TCP 连接。
     * 常规单元测试不依赖两个模块的 test-classes，更不要求目标环境或模型。
     */
    public static void main(String[] args) throws Exception {
        if(args.length!=0)throw new IllegalArgumentException("synthetic fixture only");
        var test=new OwnerTradeInterviewHttpTest();test.setup();
        Class<?> customerBridge=Class.forName("com.bkanent.customer.service.OwnerTradeCustomerRehearsal");
        Class<?> listingBridge=Class.forName("com.bkanent.listing.rag.OwnerTradeListingRehearsal");
        var customer=(AutoCloseable)customerBridge.getMethod("open",String.class,PublicKey.class,String.class)
                .invoke(null,test.keyId,test.keys.getPublic(),new String(test.customerKey,StandardCharsets.UTF_8));
        try(customer){
            UUID attestation=(UUID)customerBridge.getMethod("attestationId").invoke(customer);
            long revision=((Number)customerBridge.getMethod("identityRevision").invoke(customer)).longValue();
            var listing=(AutoCloseable)listingBridge.getMethod("open",String.class,PublicKey.class,String.class,UUID.class,long.class)
                    .invoke(null,test.keyId,test.keys.getPublic(),new String(test.listingKey,StandardCharsets.UTF_8),attestation,revision);
            try(listing){
                test.signing=(UUID)listingBridge.getMethod("signingId").invoke(listing);
                test.completion=(UUID)listingBridge.getMethod("completionId").invoke(listing);
                var listingRpc=(ListingBusinessSourceRpcService)listingBridge.getMethod("rpc").invoke(listing);
                var customerRpc=(CustomerProfileVerifyRpcService)customerBridge.getMethod("rpc").invoke(customer);
                try(var transport=new NativeOwnerTradeTransport(listingRpc,customerRpc)){
                    ReflectionTestUtils.setField(test.source,"listing",transport.listing.get());
                    ReflectionTestUtils.setField(test.source,"customer",transport.customer.get());
                    String e="/interviews/owner-trade/eligibility",o="/interviews/owner-trade/open";
                    var start=test.ok("POST",e,test.exact(),"123",test.ops);
                    assertEquals("SUCCESS",start.path("tradeOutcome").asText());
                    assertEquals("901",start.path("sellerProfileId").asText());
                    assertFalse(start.toString().contains(attestation.toString()));
                    var input=test.open("native-actual-three-domains",start.path("sourceRef").asText());
                    var original=test.ok("POST",o,input,"123",test.ops);
                    long session=original.path("sessionId").asLong();
                    assertTrue(test.monitor(session).path("ownerTrade").asBoolean());
                    assertEquals("INVITATION_REQUIRED",original.at("/ownerTradeBinding/externalParticipation").asText());
                    test.mvc.perform(test.signed("POST",e,test.exact(),"124",test.ops)).andExpect(status().isForbidden());
                    var issued=test.invite(session,"native-owner-invite-one");
                    String ref=issued.path("exchangeRef").asText();
                    var originalGuest=test.exchange(session,ref);
                    var originalLease=test.checkLease(session,issued,originalGuest);
                    test.denyExchange(session+999,ref);
                    test.denyExchange(session,originalGuest.path("credential").asText());
                    assertThrows(AuthzException.class,()->test.invitations.validate(session,ref));
                    listingBridge.getMethod("voidCompletion").invoke(listing);
                    var after=test.ok("POST",o,input,"123",test.ops);
                    assertEquals(session,after.path("sessionId").asLong());
                    assertEquals("SUCCESS",after.at("/ownerTradeBinding/tradeOutcome").asText());
                    assertEquals("FAILURE",after.at("/ownerTradeBinding/currentTradeOutcome").asText());
                    var failed=test.ok("POST",e,test.exact(),"123",test.ops);
                    var failureCase=test.ok("POST",o,test.open("native-actual-failure",failed.path("sourceRef").asText()),"123",test.ops);
                    assertTrue(failureCase.path("noSuccessPreset").asBoolean());
                    long second=failureCase.path("sessionId").asLong();
                    // 作废不撤掉原场能力；同一实际卖方及原交易的另一场独立。
                    assertTrue(test.invitations.isCurrent(originalLease));
                    test.checkLease(session,issued,test.exchange(session,ref));
                    var secondInvite=test.invite(second,"native-owner-invite-two");
                    String secondRef=secondInvite.path("exchangeRef").asText();
                    assertNotEquals(issued.path("participantId"),secondInvite.path("participantId"));
                    var secondGuest=test.exchange(second,secondRef);
                    var secondLease=test.checkLease(second,secondInvite,secondGuest);
                    test.denyExchange(second,ref);test.denyExchange(session,secondRef);
                    assertThrows(AuthzException.class,()->test.invitations.validate(second,originalGuest.path("credential").asText()));
                    String revokePath="/interviews/"+session+"/owner-invitations/"+issued.path("invitationId").asText()+"/revoke";
                    test.mvc.perform(test.signed("POST",revokePath,null,"124",test.ops)).andExpect(status().isForbidden());
                    assertEquals("REVOKED",test.ok("POST",revokePath,null,"123",test.ops).path("status").asText());
                    assertFalse(test.invitations.isCurrent(originalLease));test.denyExchange(session,ref);
                    assertTrue(test.invitations.isCurrent(secondLease));
                    // 合成H2推进有效期，不修改真实数据或系统时间。
                    test.jdbc.update("UPDATE interview_owner_invitation SET issued_ms=?,expires_ms=? WHERE session_id=?",1L,2L,second);
                    assertFalse(test.invitations.isCurrent(secondLease));test.denyExchange(second,secondRef);
                    assertEquals(2,test.jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_invitation WHERE subject_ref=901 AND subject_type='CUSTOMER_PROFILE' AND deal_ref=?",Integer.class,test.signing.toString()));
                    assertEquals(2,test.jdbc.queryForObject("SELECT COUNT(DISTINCT participant_id) FROM interview_owner_invitation",Integer.class));
                    System.out.println("SALES36_REAL_FORMAL_OWNER_TRADE_INVITATION_NATIVE_DUBBO_EXCHANGE_VOID_REVOKE_EXPIRY_OK");
                    test.mvc.perform(test.signed("POST",o,input,"123",List.of("interview.initiate","customer.read"))).andExpect(status().isForbidden());
                    customerBridge.getMethod("invalidate").invoke(customer);
                    test.mvc.perform(test.signed("POST",e,test.exact(),"123",test.ops)).andExpect(status().isForbidden());
                    assertEquals("UNKNOWN",test.ok("GET","/interviews/"+session+"/owner-trade",null,"123",test.ops).path("currentTradeOutcome").asText());
                    assertEquals(2,test.jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_trade_binding",Integer.class));
                    assertEquals(0,test.jdbc.queryForObject("SELECT COUNT(*) FROM interview_participant WHERE relation='RESPOND'",Integer.class));
                    System.out.println("OWNER_TRADE_REAL_SIGNED_HTTP_NATIVE_DUBBO_THREE_DOMAINS_OK");
                }
            }
        }
    }

    /** 仅合成隔离验收：两个真实提供方通过生产 Dubbo 序列化 TCP 连接，绝不使用真实外部地址。 */
    private static final class NativeOwnerTradeTransport implements AutoCloseable {
        final org.apache.dubbo.config.ServiceConfig<ListingBusinessSourceRpcService> listingService;
        final org.apache.dubbo.config.ServiceConfig<CustomerProfileVerifyRpcService> customerService;
        final org.apache.dubbo.config.ReferenceConfig<ListingBusinessSourceRpcService> listing;
        final org.apache.dubbo.config.ReferenceConfig<CustomerProfileVerifyRpcService> customer;
        NativeOwnerTradeTransport(ListingBusinessSourceRpcService listingProvider,CustomerProfileVerifyRpcService customerProvider)throws Exception{
            var app=new org.apache.dubbo.config.ApplicationConfig("owner-trade-three-domain-isolated");
            app.setQosEnable(false);app.setEnableFileCache(false);
            int port;
            try(var socket=new java.net.ServerSocket(0,1,java.net.InetAddress.getByName("::1"))){port=socket.getLocalPort();}
            var protocol=new org.apache.dubbo.config.ProtocolConfig("dubbo",port);
            protocol.setSerialization("fastjson2ctor");protocol.setPreferSerialization("fastjson2ctor");
            listingService=export(app,protocol,ListingBusinessSourceRpcService.class,listingProvider);
            customerService=export(app,protocol,CustomerProfileVerifyRpcService.class,customerProvider);
            listing=reference(app,port,ListingBusinessSourceRpcService.class);
            customer=reference(app,port,CustomerProfileVerifyRpcService.class);
        }
        private static <T> org.apache.dubbo.config.ServiceConfig<T> export(org.apache.dubbo.config.ApplicationConfig app,
                org.apache.dubbo.config.ProtocolConfig protocol,Class<T> type,T ref)throws Exception{
            var svc=new org.apache.dubbo.config.ServiceConfig<T>();svc.setApplication(app);svc.setProtocol(protocol);
            svc.setRegistry(new org.apache.dubbo.config.RegistryConfig("N/A"));svc.setInterface(type);svc.setRef(ref);
            svc.export();
            var url=svc.getExportedUrls().stream().filter(x->"dubbo".equals(x.getProtocol())).findFirst().orElseThrow();
            if(!java.net.InetAddress.getByName(url.getHost().replace("[","").replace("]","")).isLoopbackAddress()
                    ||!java.net.InetAddress.getByName(url.getParameter("bind.ip").replace("[","").replace("]","")).isLoopbackAddress())
                throw new IllegalStateException("isolation loopback required");
            return svc;
        }
        private static <T> org.apache.dubbo.config.ReferenceConfig<T> reference(org.apache.dubbo.config.ApplicationConfig app,int port,Class<T> type){
            var ref=new org.apache.dubbo.config.ReferenceConfig<T>();ref.setApplication(app);
            ref.setRegistry(new org.apache.dubbo.config.RegistryConfig("N/A"));ref.setInterface(type);
            ref.setUrl("dubbo://[::1]:"+port+"/"+type.getName());ref.setInjvm(false);ref.setTimeout(2500);
            ref.setRetries(0);ref.setParameters(Map.of("serialization","fastjson2ctor"));
            return ref;
        }
        @Override public void close(){
            try{listing.destroy();}finally{try{customer.destroy();}finally{try{listingService.unexport();}finally{customerService.unexport();}}}
        }
    }
    @Test void forbiddenOrStaleEvidenceCannotCreateAnyCase() throws Exception {
        var body=open("forbidden",facts.sourceRef());
        ownerVerified=false; mvc.perform(signed("POST","/interviews/owner-trade/open",body,"123",ops)).andExpect(status().isForbidden());
        ownerVerified=true;invalidProof=true;
        mvc.perform(signed("POST","/interviews/owner-trade/open",body,"123",ops)).andExpect(status().isUnauthorized());
        invalidProof=false;
        var stale=open("stale","owner-trade:"+"e".repeat(64));
        mvc.perform(signed("POST","/interviews/owner-trade/open",stale,"123",ops)).andExpect(status().isConflict());
        mvc.perform(post("/interviews/owner-trade/open").contentType("application/json").content(json.writeValueAsBytes(body))).andExpect(status().isUnauthorized());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM interview_case",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_trade_binding",Integer.class));
    }
}
