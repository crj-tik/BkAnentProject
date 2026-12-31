package com.bkanent.agent.studio;

import com.bkanent.common.authz.*;
import com.sun.net.httpserver.*;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.security.*;
import java.util.concurrent.Executors;

/** 仅本机测试的网关签发方；忽略客户端自报身份，输入仅接受本轮两个随机票据。 */
final class TestGateway implements AutoCloseable {
    private static final SecureRandom RAND=new SecureRandom();
    static String random(){byte[] material=new byte[32];RAND.nextBytes(material);return Base64.getUrlEncoder().withoutPadding().encodeToString(material);}
    final String token=random(), reviewer=random(), revoked=random(), transport=random();
    final KeyPair key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    final KeyPair gatewayPair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair(), agentPair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    final com.bkanent.auth.authorization.StudioListingAuthFixture auth;
    final String reviewerAccess;
    final java.util.concurrent.atomic.AtomicBoolean didRevoke=new java.util.concurrent.atomic.AtomicBoolean();
    final HttpServer proxy=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final java.util.concurrent.ExecutorService pool=Executors.newFixedThreadPool(3);
    static final List<String> BROKER=List.of("agent.chat.use","agent.workflow.read","agent.workflow.artifact.read","customer.read","listing.create","listing.read","listing.status.update.own");
    static final List<String> REVIEWER=List.of("agent.workflow.read","listing.application.review");
    TestGateway()throws Exception{
        auth=new com.bkanent.auth.authorization.StudioListingAuthFixture(key,"local-test-auth",gatewayPair,"local-test-gateway",agentPair,"local-agent-bind",123L,41L,900L,1900L,100L,Set.copyOf(BROKER));
        reviewerAccess=auth.addReviewer(456L,Set.copyOf(REVIEWER));
    }
    void start(String target){proxy.createContext("/",x->{try{xchg(x,target);}catch(Exception e){String why=e instanceof AuthzException err?err.code().name():e.getClass().getSimpleName();System.err.println("回环网关未通过："+why);try{x.sendResponseHeaders(e instanceof AuthzException err?err.code().httpStatus():502,-1);}catch(Exception ignored){}}finally{x.close();}});proxy.setExecutor(pool);proxy.start();}
    String origin(){return "http://127.0.0.1:"+proxy.getAddress().getPort();}
    public void close(){proxy.stop(0);pool.shutdownNow();}
    private void xchg(HttpExchange x,String target)throws Exception{
        var u=x.getRequestURI();String path=AuthzWireCodec.validatePath(u.getRawPath());boolean agent=path.startsWith("/agent/studio/") || Boolean.getBoolean("bkListingGraph.enabled") && (path.equals("/agent/supervisor/workflows/state") || path.equals("/agent/supervisor/approvals/callback"));
        if(!agent&&!path.equals("/listings")&&!path.startsWith("/listings/")){x.sendResponseHeaders(404,-1);return;}
        String header=x.getRequestHeaders().getFirst("Authorization");String actor,tok;
        boolean reduced=("Bearer "+revoked).equals(header);
        if(("Bearer "+token).equals(header)||reduced){actor="123";}
        else if(("Bearer "+reviewer).equals(header)){actor="456";}
        else{x.sendResponseHeaders(401,-1);return;}
        byte[] body=x.getRequestBody().readNBytes(1024*1024+1);if(body.length>1024*1024){x.sendResponseHeaders(413,-1);return;}
        long now=Instant.now().getEpochSecond();String aud=agent?"agent-service":"listing-master-service",hash=AuthzCanonicalHash.bodyHash(body),nonce=random();
        var b=new RequestBinding("gateway",aud,x.getRequestMethod(),path,path,AuthzWireCodec.parseQuery(u.getRawQuery()),UUID.randomUUID().toString(),null,null,hash,hash,nonce,now,now+60);
        // 三个外部测试票据仅用于同壳选择用例；下游均收原 Auth 签发的真实令牌，撤权走原仓库。
        if(reduced&&didRevoke.compareAndSet(false,true))auth.revokeSubmissionPermission();
        tok="123".equals(actor)?auth.token():reviewerAccess;header="Bearer "+tok;
        String h=AuthzCanonicalHash.resolveRequestHash(tok,b);
        var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,b.requestId(),h,b.nonce(),now,now+60,AuthzContract.ALGORITHM,"local-test-gateway",null),gatewayPair.getPrivate());
        var effective=auth.provider.resolveRequestAuthorization(tok,b,proof);
        var q=HttpRequest.newBuilder(URI.create(target+u.toASCIIString())).timeout(Duration.ofSeconds(25)).method(x.getRequestMethod(),HttpRequest.BodyPublishers.ofByteArray(body))
             .header("Authorization",header).header("Content-Type","application/json").header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
             .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(effective)).build();
        var response=client.send(q,HttpResponse.BodyHandlers.ofByteArray());x.getResponseHeaders().set("Content-Type",response.headers().firstValue("Content-Type").orElse("application/json"));
        x.sendResponseHeaders(response.statusCode(),response.body().length);x.getResponseBody().write(response.body());
    }
}
