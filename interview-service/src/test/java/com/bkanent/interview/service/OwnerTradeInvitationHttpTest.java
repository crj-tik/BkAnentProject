package com.bkanent.interview.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.interview.OwnerTradeInterview;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import com.bkanent.interview.entity.InterviewSessionEntity;
import com.bkanent.interview.runtime.OwnerTradeInvitationController;
import com.bkanent.interview.security.InterviewAuthorizationFilter;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OwnerTradeInvitationHttpTest {
    private final ObjectMapper json=new ObjectMapper();
    private final UUID signing=UUID.randomUUID(),completion=UUID.randomUUID(),attestation=UUID.randomUUID();
    private final String keyId="test-invitation-auth",token="synthetic-management-bearer";
    private final List<String> ops=List.of("interview.initiate","customer.read","listing.transfer.evidence.write.own");
    private JdbcTemplate jdbc;private JdbcTransactionManager manager;private KeyPair keys;
    private MockMvc mvc,guestMvc;private OwnerTradeInvitationService service;
    private InterviewAuthorizationService auth;private InterviewOwnerTradeSourceClient source;
    private OwnerTradeInterviewBindingStore bindings;private OwnerTradeInterview.Facts facts;
    private ObjectProvider<OwnerTradeInvitationDelivery> delivery;
    @BeforeEach void setup() throws Exception{
        keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ds=new DriverManagerDataSource("jdbc:h2:mem:owner-invite-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);manager=new JdbcTransactionManager(ds);
        jdbc.execute("CREATE TABLE interview_session(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE interview_case(id BIGINT PRIMARY KEY)");
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory"));
        table(Files.readString(root.resolve("sql/migrations/20261228_interview_owner_trade_binding.sql")),"interview_owner_trade_binding");
        String schema=Files.readString(root.resolve("sql/migrations/20261229_interview_owner_invitations.sql"));
        table(schema,"interview_owner_invitation");table(schema,"interview_owner_respond_lease");
        bindings=new OwnerTradeInterviewBindingStore(jdbc);
        facts=facts(null);
        for(long id:List.of(11L,12L)){
            jdbc.update("INSERT INTO interview_session(id) VALUES(?)",id);jdbc.update("INSERT INTO interview_case(id) VALUES(?)",id+100);
            bindings.insert(new OwnerTradeInterviewBindingStore.Binding(id,id+100,123,41,"open-"+id,"f".repeat(64),facts,10000,1,0));
        }
        auth=mock(InterviewAuthorizationService.class);
        when(auth.isEnabled()).thenReturn(true);
        when(auth.isOwnerTrade(11L)).thenReturn(true);when(auth.isOwnerTrade(12L)).thenReturn(true);
        when(auth.requireSession(anyLong())).thenAnswer(invocation->{
            Long id=invocation.getArgument(0);var row=new InterviewSessionEntity();row.setId(id);row.setCaseId(id+100);row.setCreatedByUserId(123L);
            row.setEntrySource("OWNER_TRADE");row.setStatus("QUESTIONS_CONFIRMED");return row;
        });
        source=mock(InterviewOwnerTradeSourceClient.class);
        when(source.qualify(anyLong(),any(),any(),any())).thenAnswer(invocation->facts);
        when(source.requireCaller(any())).thenAnswer(invocation->InterviewAuthorizationScope.requireGatewayResponse());
        delivery=mock(ObjectProvider.class);
        when(delivery.getIfAvailable()).thenReturn(new OwnerTradeInvitationSimulation());
        service=new OwnerTradeInvitationService(jdbc,bindings,source,auth,manager,delivery,true);
        var props=new InterviewAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(keyId,ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        mvc=MockMvcBuilders.standaloneSetup(new OwnerTradeInvitationController(service)).addFilters(new InterviewAuthorizationFilter(props)).build();
        // 匿名交换的网关精确适配由独立边界测试覆盖；这里直接测试真实控制器及持久服务。
        guestMvc=MockMvcBuilders.standaloneSetup(new OwnerTradeInvitationController(service)).build();
    }
    private OwnerTradeInterview.Facts facts(UUID voidId){
        Long vm=voidId==null?null:10000L;
        return new OwnerTradeInterview.Facts(101,signing,completion,21,attestation.toString(),5,101,9000,voidId,vm,
                OwnerTradeInterview.sourceRef(101,signing,completion,21,attestation.toString(),5,101,9000,"c".repeat(64),voidId,vm),
                voidId==null?OwnerTradeInterview.Outcome.SUCCESS:OwnerTradeInterview.Outcome.FAILURE);
    }
    private void table(String sql,String name){
        var m=Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS "+name+" \\((.*?)\\) ENGINE=InnoDB").matcher(sql);
        assertTrue(m.find());
        jdbc.execute("CREATE TABLE "+name+" ("+m.group(1).replaceAll(" CHARACTER SET ascii COLLATE ascii_bin","")+")");
    }
    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String method,String path,Map<String,?> body,String actor,List<String> privileges)throws Exception{
        byte[] bytes=body==null?new byte[0]:json.writeValueAsBytes(body);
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
        return (method.equals("GET")?get(path):post(path)).content(bytes).contentType("application/json")
                .header("Authorization","Bearer "+token).header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snap,ctx,fresh)))
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(bind));
    }
    private JsonNode data(ResultActions result)throws Exception{
        return json.readTree(result.andExpect(status().isOk()).andExpect(header().string("Cache-Control",org.hamcrest.Matchers.containsString("no-store")))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }
    private JsonNode create(long session,String key)throws Exception{
        return data(mvc.perform(request("POST","/interviews/"+session+"/owner-invitations",Map.of("requestId",key,"phone","13000000000"),"123",ops)));
    }
    private ResultActions exchange(long session,String token)throws Exception{
        return guestMvc.perform(post("/interviews/external/owner-invitations/exchange").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("sessionId",session,"exchangeRef",token))));
    }
    @Test void exactBindingHashOnlyIndependentScenesAndRevocation()throws Exception{
        var one=create(11,"one");var raw=one.path("exchangeRef").asText();
        assertTrue(raw.matches("oi1_[A-Za-z0-9_-]{43}"));
        assertTrue(Instant.parse(one.path("expiresAt").asText()).isAfter(Instant.now()));
        assertEquals("ISOLATED_SIMULATED",one.path("deliveryStatus").asText());
        assertFalse(one.path("independentIdentityVerified").asBoolean(true));
        assertEquals(AuthzCanonicalHash.bodyHash(raw.getBytes(StandardCharsets.UTF_8)),
                jdbc.queryForObject("SELECT secret_hash FROM interview_owner_invitation WHERE session_id=11",String.class));
        assertTrue(create(11,"one").path("exchangeRef").isNull());
        var two=create(12,"two");
        assertNotEquals(one.path("participantId"),two.path("participantId"));
        exchange(12,raw).andExpect(status().isForbidden());
        var leaseReceipt=data(exchange(11,raw));
        String credential=leaseReceipt.path("credential").asText();
        assertTrue(Instant.parse(leaseReceipt.path("expiresAt").asText()).isAfter(Instant.now()));
        assertEquals("RESPOND",leaseReceipt.path("purpose").asText());assertFalse(leaseReceipt.path("independentIdentityVerified").asBoolean(true));
        var lease=service.validate(11,credential);
        assertThrows(AuthzException.class,()->service.validate(12,credential));
        assertThrows(AuthzException.class,()->service.validate(11,raw));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM interview_owner_respond_lease WHERE credential_hash=?",Integer.class,
                AuthzCanonicalHash.bodyHash(credential.getBytes(StandardCharsets.UTF_8))));
        new TransactionTemplate(manager).executeWithoutResult(s->{service.requireStartEligible(11);service.requireCurrentForUpdate(lease);});
        facts=facts(UUID.randomUUID());assertTrue(service.isCurrent(lease));
        mvc.perform(request("POST","/interviews/11/owner-invitations/"+one.path("invitationId").asText()+"/revoke",null,"124",ops))
                .andExpect(status().isForbidden());
        data(mvc.perform(request("POST","/interviews/11/owner-invitations/"+one.path("invitationId").asText()+"/revoke",null,"123",ops)));
        assertFalse(service.isCurrent(lease));exchange(11,raw).andExpect(status().isForbidden());
        var again=create(11,"again");
        assertEquals(one.path("participantId"),again.path("participantId"));assertEquals(2,again.path("relationRevision").asInt());
        assertTrue(service.isCurrent(service.validate(11,data(exchange(11,again.path("exchangeRef").asText())).path("credential").asText())));
        assertFalse(service.isCurrent(lease));
    }
    @Test void roleMissingExpiredAndDisabledFailClosed()throws Exception{
        mvc.perform(request("POST","/interviews/11/owner-invitations",Map.of("requestId","no"),"123",List.of("interview.read")))
                .andExpect(status().isForbidden());
        var created=create(11,"yes");var raw=created.path("exchangeRef").asText();var credential=data(exchange(11,raw)).path("credential").asText();
        var disabled=new OwnerTradeInvitationService(jdbc,bindings,source,auth,manager,delivery,false);
        assertThrows(AuthzException.class,()->disabled.exchange(new OwnerTradeInvitationService.ExchangeInput(11,raw)));
        assertThrows(AuthzException.class,()->disabled.validate(11,credential));
        jdbc.update("UPDATE interview_owner_respond_lease SET expires_ms=issued_ms+1 WHERE session_id=11");
        assertThrows(AuthzException.class,()->service.validate(11,credential));
        jdbc.update("UPDATE interview_owner_invitation SET expires_ms=issued_ms+1 WHERE session_id=11");
        exchange(11,raw).andExpect(status().isUnauthorized());
        assertFalse(created.toString().contains("13000000000"));
    }
}
