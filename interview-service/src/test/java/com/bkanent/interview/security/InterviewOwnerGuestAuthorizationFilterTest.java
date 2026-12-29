package com.bkanent.interview.security;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.common.authz.InterviewOwnerGuestIngress.*;

class InterviewOwnerGuestAuthorizationFilterTest {
    private static final String EX_SECRET="oi1_"+"a".repeat(43);
    private static final String CREDENTIAL="or1_"+"b".repeat(43);
    private static final String ID="12345678-1234-1234-1234-123456789abc";
    private static final String SESSION=SESSION_ROOT+"12/";
    private static final String EX_BODY="{\"sessionId\":12,\"exchangeRef\":\""+EX_SECRET+"\"}";
    private static final String TURN_BODY="{\"content\":\"合成回答\",\"idempotencyKey\":\""+ID+"\"}";

    private InterviewAuthorizationFilter filter(boolean guest)throws Exception{
        var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var props=new InterviewAuthorizationProperties();props.setEnabled(true);props.setOwnerGuestEnabled(guest);
        props.setAuthorityPublicKeys(Map.of("synthetic-auth",ServiceIdentityCrypto.encodePublicKey(key.getPublic())));
        return new InterviewAuthorizationFilter(props);
    }
    private MockHttpServletRequest req(String method,String path,String body){
        var r=new MockHttpServletRequest(method,path);
        if(body!=null){r.setContentType("application/json");r.setContent(body.getBytes(StandardCharsets.UTF_8));}
        return r;
    }
    private MockHttpServletRequest withCred(String method,String path,String body){
        var r=req(method,path,body);r.addHeader(RESPOND_CREDENTIAL,CREDENTIAL);return r;
    }
    private void blocked(InterviewAuthorizationFilter f,MockHttpServletRequest request,int status)throws Exception{
        var resp=new MockHttpServletResponse();var called=new AtomicBoolean();
        f.doFilter(request,resp,(r,s)->called.set(true));assertFalse(called.get());assertEquals(status,resp.getStatus());
        assertFalse(resp.getContentAsString().contains(EX_SECRET));assertFalse(resp.getContentAsString().contains(CREDENTIAL));
    }
    @Test void independentGuestReadsAndWritesHaveNoPlatformActorOrInjectedHeader()throws Exception{
        var f=filter(true);
        for(var request:java.util.List.of(req("POST",EXCHANGE,EX_BODY),withCred("POST",SESSION+"turns",TURN_BODY),
                withCred("GET",SESSION+"current",null),withCred("GET",SESSION+"replies/"+ID,null))){
            request.addHeader("X-Arbitrary-Business-Identity","fake");
            var resp=new MockHttpServletResponse();var called=new AtomicBoolean();
            f.doFilter(request,resp,(r,s)->{
                called.set(true);var http=(HttpServletRequest)r;
                assertNull(http.getHeader("X-Arbitrary-Business-Identity"));
                assertThrows(AuthzException.class,InterviewAuthorizationScope::requireActorId);
                assertEquals(request.getHeader(RESPOND_CREDENTIAL),http.getHeader(RESPOND_CREDENTIAL));
                assertArrayEquals(request.getContentAsByteArray()==null?new byte[0]:request.getContentAsByteArray(),http.getInputStream().readAllBytes());
            });
            assertTrue(called.get());assertEquals("no-store",resp.getHeader("Cache-Control"));assertEquals("no-referrer",resp.getHeader("Referrer-Policy"));
        }
        // 内部旧路径仍要求原平台签名（直接服务不能用guest替代）。
        blocked(f,req("GET","/interviews/12/stream",null),401);
    }
    @Test void sharedBoundaryRejectsAliasesMixedCredentialsForgedHeaderAndContentSecret()throws Exception{
        var f=filter(true);
        blocked(filter(false),req("POST",EXCHANGE,EX_BODY),404);
        blocked(f,req("GET",EXCHANGE,null),403);
        blocked(f,req("POST",EXCHANGE+"/",EX_BODY),403);
        var q=req("POST",EXCHANGE,EX_BODY);q.setQueryString("x=x");blocked(f,q,403);
        for(String name:java.util.List.of("Authorization","Cookie","X-Ticket","X-Bkanent-Authz-Response","X-Authenticated-User-Id")){
            var mixed=withCred("POST",SESSION+"turns",TURN_BODY);mixed.addHeader(name,"synthetic");blocked(f,mixed,403);
        }
        blocked(f,req("GET",SESSION+"current",null),401);
        var duplicate=withCred("GET",SESSION+"current",null);duplicate.addHeader(RESPOND_CREDENTIAL,CREDENTIAL);blocked(f,duplicate,401);
        blocked(f,withCred("GET",SESSION_ROOT+"9223372036854775808/current",null),403);
        blocked(f,withCred("GET",SESSION+"current","{}"),415);
        blocked(f,withCred("POST",SESSION+"turns","{\"content\":\""+CREDENTIAL+"\",\"idempotencyKey\":\""+ID+"\"}"),400);
        blocked(f,req("POST",EXCHANGE,"{\"sessionId\":12,\"exchangeRef\":\""+EX_SECRET+"\",\"unexpected\":1}"),400);
        blocked(f,withCred("GET","/interviews/12/stream",null),403);
        blocked(f,withCred("GET","/mcp",null),403);
        var props=new InterviewAuthorizationProperties();props.setOwnerGuestEnabled(true);
        assertThrows(IllegalStateException.class,props::validate);
        System.out.println("SALES36_GUEST_INTERVIEW_DIRECT_BOUNDARY_NO_PLATFORM_ACTOR_OR_MIXED_CREDENTIALS_OK");
    }
    @Test void newCredentialShapeRejectedEvenOutsideExternalNamespaceAndWhenFeatureOff()throws Exception{
        var f=filter(true);
        blocked(f,req("GET","/interviews/"+EX_SECRET,null),403);
        blocked(f,req("GET","/mcp/%6F%72%31%5F"+"b".repeat(43),null),403);
        var q=req("GET","/actuator/health",null);q.setQueryString("unrelated="+CREDENTIAL);blocked(f,q,403);
        var encoded=req("GET","/mcp",null);encoded.setQueryString("%6F%69%31%5F"+"a".repeat(43)+"=x&bad=%ZZ");
        blocked(filter(false),encoded,403);
        var normal=req("GET","/actuator/health",null);normal.setQueryString("unrelated=oi1_short");
        var called=new AtomicBoolean();f.doFilter(normal,new MockHttpServletResponse(),(r,s)->called.set(true));assertTrue(called.get());
        System.out.println("SALES36_GUEST_URL_SHAPE_DIRECT_NON_GUEST_AND_DISABLED_REJECTED_OK");
    }
}
