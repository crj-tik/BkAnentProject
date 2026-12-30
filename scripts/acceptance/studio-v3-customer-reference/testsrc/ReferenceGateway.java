package com.bkanent.agent.studio;

import com.bkanent.common.authz.*;
import com.sun.net.httpserver.*;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.security.*;
import java.util.concurrent.Executors;

/** 仅合成测试身份及实时纯角色权限，所有真源与隐私 scope 由真实域入口重新校验。 */
final class ReferenceGateway implements AutoCloseable {
 static final SecureRandom RAND=new SecureRandom();
 static String random(){byte[] b=new byte[32];RAND.nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
 static final String KEY="local-test-auth";
 final String token=random(),other=random(),revoked=random();
 final KeyPair key;
 final String keyId;
 final long principal,secondary,broker,otherBroker,company,store;
 final boolean projectMatch;
 final String transport;

 final java.util.concurrent.atomic.AtomicBoolean didRevoke=new java.util.concurrent.atomic.AtomicBoolean();
 final HttpServer proxy=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
 private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
 private final java.util.concurrent.ExecutorService pool=Executors.newFixedThreadPool(3);
 ReferenceGateway()throws Exception{
    this(KeyPairGenerator.getInstance("Ed25519").generateKeyPair(),KEY,random(),21,22,41,42,51,61,false);
 }
 ReferenceGateway(KeyPair key,String keyId,String transport,long principal,long secondary,long broker,long otherBroker,
                  long company,long store,boolean projectMatch)throws Exception{
    this.key=key;this.keyId=keyId;this.transport=transport;this.principal=principal;this.secondary=secondary;
    this.broker=broker;this.otherBroker=otherBroker;this.company=company;this.store=store;this.projectMatch=projectMatch;
 }
 List<String> grants(long actor){
    if(actor==principal&&didRevoke.get())return List.of("agent.chat.use","agent.workflow.read");
    if(projectMatch&&Boolean.getBoolean("studioCustomerClosure.loopback"))return List.of("agent.chat.use","agent.workflow.read","customer.read","customer.match.own","listing.read","customer.update.own");
    if(projectMatch)return List.of("agent.chat.use","agent.workflow.read","customer.read","customer.match.own","listing.read");
    return List.of("agent.chat.use","agent.workflow.read","customer.read");
 }
 void start(String target){proxy.createContext("/",x->{try{xchg(x,target);}catch(Exception e){
    String code=e instanceof AuthzException err?err.code().name():e.getClass().getSimpleName();
    System.err.println("隔离网关拒绝："+code);
    try{x.sendResponseHeaders(e instanceof AuthzException err?err.code().httpStatus():502,-1);}catch(Exception ignored){}
 }finally{x.close();}});proxy.setExecutor(pool);proxy.start();}
 String origin(){return "http://127.0.0.1:"+proxy.getAddress().getPort();}
 public void close(){proxy.stop(0);pool.shutdownNow();}
 private void xchg(HttpExchange x,String target)throws Exception{
    var u=x.getRequestURI();String path=AuthzWireCodec.validatePath(u.getRawPath());String method=x.getRequestMethod();
    boolean agent=path.equals("/agent/studio/v3/conversations")||path.startsWith("/agent/studio/v3/conversations/")
            ||projectMatch&&method.equals("GET")&&path.matches("/agent/studio/v1/works/[0-9a-f-]{36}")
            ||projectMatch&&Boolean.getBoolean("studioCustomerClosure.loopback")&&path.matches("/agent/studio/v1/works/[0-9a-f-]{36}/(?:commands(?:/[A-Za-z0-9._-]+)?|runs|context)");
    boolean customer=path.equals("/customers")||path.startsWith("/customers/");
    if(!(agent&&(method.equals("GET")||method.equals("POST"))||customer&&method.equals("GET"))){x.sendResponseHeaders(404,-1);return;}
    if(!agent&&!path.matches("/customers(?:/[1-9][0-9]{0,18}|/persons(?:/[0-9a-f-]{36})?|/buyer-project-relations(?:/[1-9][0-9]{0,18})?)?")
            &&!(projectMatch&&method.equals("GET")&&path.matches("/customers/matching-records/[0-9a-f-]{36}"))
            &&!(projectMatch&&Boolean.getBoolean("studioCustomerClosure.loopback")&&method.equals("GET")&&path.matches("/customers/matching-runtime/[0-9a-f-]{36}(?:/closure-preview)?"))){
        x.sendResponseHeaders(404,-1);return;}
    String header=x.getRequestHeaders().getFirst("Authorization");long actor;String access;
    if(("Bearer "+token).equals(header)||("Bearer "+revoked).equals(header)){
        actor=principal;access=token;if(("Bearer "+revoked).equals(header))didRevoke.set(true);
    }else if(("Bearer "+other).equals(header)){actor=secondary;access=other;}
    else{x.sendResponseHeaders(401,-1);return;}
    byte[] body=x.getRequestBody().readNBytes(1024*1024+1);if(body.length>1024*1024){x.sendResponseHeaders(413,-1);return;}
    long now=Instant.now().getEpochSecond(),revision=actor==principal&&didRevoke.get()?2:1;
    String aud=agent?"agent-service":"customer-service",hash=AuthzCanonicalHash.bodyHash(body),nonce=random();
    var b=new RequestBinding("gateway",aud,method,path,path,AuthzWireCodec.parseQuery(u.getRawQuery()),
            UUID.randomUUID().toString(),null,null,hash,hash,nonce,now,now+60);
    var ids=Map.of("COMPANY",company,"BROKER",actor==principal?broker:otherBroker,"ORG_STORE",store);
    var ops=grants(actor);String uid=Long.toString(actor);
    var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(uid,revision,1,false,ops,null,ids,AuthzContract.ALGORITHM,keyId,null),key.getPrivate());
    String perms=AuthzCanonicalHash.snapshotHash(snapshot);
    var ctx=AuthzSignature.sign(new AuthorizationContext(uid,revision,1,perms,ops,aud,b.requestId(),null,null,b.policyDigest(),
            AuthzCanonicalHash.resolveRequestHash(access,b),nonce,now,now+60,now+60,ids,AuthzContract.ALGORITHM,keyId,null),key.getPrivate());
    var fresh=AuthzSignature.sign(new AuthzFreshness(uid,revision,1,AuthorizationStatus.ACTIVE,perms,now,now+30,nonce,
            AuthzContract.ALGORITHM,keyId,null),key.getPrivate());
    var auth=new AuthzResponse(snapshot,ctx,fresh);
    var q=HttpRequest.newBuilder(URI.create(target+u.toASCIIString())).timeout(Duration.ofSeconds(25))
      .method(method,HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization","Bearer "+access).header("Content-Type","application/json")
      .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
      .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(auth)).build();
    var res=client.send(q,HttpResponse.BodyHandlers.ofByteArray());x.getResponseHeaders().set("Content-Type",res.headers().firstValue("Content-Type").orElse("application/json"));
    x.sendResponseHeaders(res.statusCode(),res.body().length);x.getResponseBody().write(res.body());
 }
}
