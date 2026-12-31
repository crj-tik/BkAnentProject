package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.registry.*;
import com.bkanent.agent.security.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.*;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.*;
import org.springframework.http.*;
import static org.mockito.Mockito.*;
/** 仅回环测试桥。原 Auth 签名、原控制器和实际工作图处理请求，仅通用分类模型输出由夹具固定。 */
public final class StudioScopedBrowser {
    public record DomainRoute(String audience,BiPredicate<String,String> offers,MockMvc mvc){}
    static final String V3="/agent/studio/v3/conversations";
    static boolean isAgent(String method,String path){
        if(method.equals("GET")&&(path.equals("/agent/studio/v1/capabilities")||path.matches("/agent/studio/v1/works(?:/[\\w-]+(?:/runs|/messages|/artifacts)?)?")))return true;
        if(method.equals("GET"))return path.equals(V3)||path.matches(V3+"/[\\w:-]+(?:/(?:events|messages|works)|/requests/[\\w:-]+|/receipts/[\\w:-]+)?");
        return method.equals("POST")&&(path.equals(V3)||path.matches(V3+"/[\\w:-]+/messages"));
    }
    static final class Identity extends StudioIdentity{
        final StudioScopedGraphActual.Suite s;
        Identity(StudioScopedGraphActual.Suite suite){super(null,null,null);s=suite;}
        StudioIdentity actual(){var req=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();return new StudioIdentity(new AgentPrincipalContext(req,s.identity,s.keys),s.identity,req);}
        @Override public AuthenticatedPrincipal authenticated(){return actual().authenticated();}
        @Override public boolean can(String op){return actual().can(op);}
        @Override public void require(String op){actual().require(op);}
        @Override public String owner(){return actual().owner();}
        @Override public void requireVersionedEntry(){actual().requireVersionedEntry();}
    }
    static final SecureRandom RANDOM=new SecureRandom();
    private static MockMvc studio(StudioScopedGraphActual.Suite s,List<StudioScopedActionAdapter> actions,List<StudioConversationIngress.RefAdapter> refs,List<DomainRoute> original)throws Exception{
        var f=s.f;
        var execution=new StudioScopedActionExecution(f.db,f.json,f.mapper,new StudioScopedActionTransport(s.store,s.keys,s.beans.getBeanProvider(AuthAuthorizationRpcService.class)),actions);
        s.graph.bindStudioScopedActions(execution);
        var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),refs);ingress.bindScopedActions(execution);
        var notices=new StudioConversationEvents(f.db,f.json,f.conversations,s.queries,List.of(execution));
        var filter=new AgentRagCredentialFilter(s.lease,s.keys,s.beans.getBeanProvider(AgentAuthorizationConsumer.class),s.beans.getBeanProvider(AuthAuthorizationRpcService.class),Clock.systemUTC());
        var registry=mock(AgentRegistry.class);var descriptors=new ArrayList<RegisteredAgentDescriptor>();
        for(String audience:original.stream().map(DomainRoute::audience).distinct().toList()){
            String domain=switch(audience){case "listing-master-service"->"listing"; case "customer-service"->"customer";case "marketing-content-service"->"marketing";case "interview-service"->"interview";default->throw new IllegalArgumentException("测试领域未知");};
            var name=domain+"-agent";var card=new com.bkanent.common.agent.AgentCard(name,domain,"已挂载原业务控制器","1.0.0",List.of(),List.of(domain),true,true,"http://"+audience+"/a2a",List.of("text"),List.of("text"));
            descriptors.add(new RegisteredAgentDescriptor(name,"http://"+audience,"/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of()));
        }
        when(registry.listDescriptors()).thenReturn(List.copyOf(descriptors));var caps=new StudioCapabilityService(registry);
        caps.setStudioIndependentTextEnabled(original.stream().anyMatch(r->"marketing-content-service".equals(r.audience())));
        var identity=new Identity(s);var artifacts=new StudioArtifactsService(f.db,f.json,s.queries,f.workspaces,null);
        return MockMvcBuilders.standaloneSetup(new StudioController(identity,f.workspaces,artifacts,caps,null),new StudioConversationController(identity,f.conversations),new StudioConversationCommandController(identity,ingress),new StudioConversationEventController(identity,notices))
             .setControllerAdvice(new StudioExceptionHandler(),new StudioV3AuthorizationAdvice()).addFilters(filter).build();
    }
    private static void raw(HttpExchange ex,int status,byte[] body)throws Exception{
        ex.getResponseHeaders().set("Content-Type","application/json;charset=UTF-8");
        ex.sendResponseHeaders(status,body.length==0?-1:body.length);if(body.length>0)ex.getResponseBody().write(body);
    }
    private static Map<String,Object> user(long id){return Map.of("userId",id,"username","synthetic_"+id,"displayName","合成测试用户","roleCode","UNKNOWN","tenantCode","test");}
    public static void serve(StudioScopedGraphActual.Suite s,Path ready,List<StudioScopedActionAdapter> actions,List<StudioConversationIngress.RefAdapter> refs,Function<JsonNode,String> testGoal,List<DomainRoute> routes,Map<String,Object> metadata)throws Exception{
        var web=studio(s,actions,refs,routes);var mapper=s.f.mapper;
        var file=ready.toAbsolutePath().normalize();if(Files.exists(file,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("ready 文件已存在");
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),16);var worker=Executors.newSingleThreadExecutor();
        server.setExecutor(worker);server.createContext("/",x->{
            try{
                x.getResponseHeaders().set("Cache-Control","no-store");var origin=x.getRequestHeaders().getFirst("Origin");var method=x.getRequestMethod();
                if(origin!=null){if(!origin.matches("http://(?:127\\.0\\.0\\.1|localhost):[0-9]{1,5}")){x.sendResponseHeaders(403,-1);return;}
                    x.getResponseHeaders().set("Access-Control-Allow-Origin",origin);x.getResponseHeaders().set("Vary","Origin");x.getResponseHeaders().set("Access-Control-Allow-Headers","Authorization,Content-Type,Accept");
                    x.getResponseHeaders().set("Access-Control-Allow-Methods","GET,POST,PUT,OPTIONS");}
                if(method.equals("OPTIONS")){x.sendResponseHeaders(204,-1);return;}
                var auth=x.getRequestHeaders().getFirst("Authorization");if(auth==null||!auth.startsWith("Bearer ")){x.sendResponseHeaders(401,-1);return;}
                String bearer=auth.substring(7);var actor=s.identity.resolvePrincipal(bearer);
                if(actor==null||actor.userId()==null){x.sendResponseHeaders(401,-1);return;}
                var uri=x.getRequestURI();var path=uri.getPath();
                if(path.equals("/auth/me")&&method.equals("GET")){raw(x,200,mapper.writeValueAsBytes(ApiResponse.ok(user(actor.userId()))));return;}
                if(Boolean.getBoolean("bk.v3.explicitSafety")&&method.equals("POST")&&path.equals("/agent/supervisor/approvals/callback")){
                    var bytes=x.getRequestBody().readNBytes(65537);if(bytes.length>65536){x.sendResponseHeaders(413,-1);return;}
                    var reply=s.callback(bytes,bearer);raw(x,reply.getStatus(),reply.getContentAsByteArray());return;
                }
                boolean agent=isAgent(method,path);
                var dest=agent?new DomainRoute("agent-service",(m,p)->true,web):routes.stream().filter(r->r.offers.test(method,path)).findFirst().orElse(null);
                if(dest==null){x.sendResponseHeaders(404,-1);return;}
                var body=x.getRequestBody().readNBytes(65537);if(body.length>65536){x.sendResponseHeaders(413,-1);return;}
                boolean submitting=agent&&method.equals("POST")&&path.endsWith("/messages");
                if(submitting){
                    var goal=testGoal.apply(mapper.readTree(body));
                    if(goal==null||!goal.matches("[A-Z_]{2,60}")){x.sendResponseHeaders(422,-1);return;}
                    s.f.modelDecision.set(mapper.writeValueAsString(mapper.createObjectNode().put("intent","NEW_WORK").putNull("selection").put("reply","").put("goalEvidence",goal)));s.selected.set(0);
                }
                long now=Instant.now().getEpochSecond();byte[] n=new byte[32];RANDOM.nextBytes(n);String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(n);
                var binding=new RequestBinding("gateway",dest.audience(),method,path,path,AuthzWireCodec.parseQuery(uri.getRawQuery()),UUID.randomUUID().toString(),null,null,AuthzCanonicalHash.bodyHash(body),"c".repeat(64),nonce,now,now+30);
                var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,binding.requestId(),AuthzCanonicalHash.resolveRequestHash(bearer,binding),nonce,now,now+30,AuthzContract.ALGORITHM,"k-gateway",null),s.gateway.getPrivate());
                var response=s.auth.provider.resolveRequestAuthorization(bearer,binding,proof);
                var request=MockMvcRequestBuilders.request(HttpMethod.valueOf(method),uri).header("Authorization",auth)
                    .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(binding)).header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(response));
                if(body.length>0)request.contentType(MediaType.APPLICATION_JSON).content(body);
                var reply=dest.mvc().perform(request).andReturn().getResponse();
                if(submitting&&reply.getStatus()/100==2){
                    var run=s.scheduled.getAndSet(null);
                    if(run!=null){try(var lease=s.lease.openLease(run.requestId(),run.userId())){var completed=s.runner.execute(run);
                        System.out.println("原工作图状态："+completed.status());}}
                }
                raw(x,reply.getStatus(),reply.getContentAsByteArray());
            }catch(AuthzException e){try{raw(x,e.code().httpStatus(),mapper.writeValueAsBytes(Map.of("code",e.code().name())));}catch(Exception ignored){}}
            catch(Exception e){System.err.println("隔离请求失败："+e.getClass().getSimpleName());try{x.sendResponseHeaders(503,-1);}catch(Exception ignored){}}
            finally{x.close();}
        });
        server.start();Path tmp=null;boolean installed=false;
        try{var data=new LinkedHashMap<String,Object>(metadata);data.put("origin","http://127.0.0.1:"+server.getAddress().getPort());data.put("token",s.auth.token());data.put("user",user(123L));data.put("conversationId",s.cid);
            data.put("expiresAt",Instant.now().plusSeconds(540).toString());data.put("pid",ProcessHandle.current().pid());
            tmp=Files.createTempFile(file.getParent(),".scoped-ready-",".json",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(tmp,mapper.writeValueAsBytes(data));Files.createLink(file,tmp);installed=true;
            System.out.println("SCOPED_BROWSER_READY");long stop=System.nanoTime()+TimeUnit.SECONDS.toNanos(540);
            while(System.nanoTime()<stop&&Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))Thread.sleep(200);
        }finally{server.stop(0);worker.shutdownNow();if(installed&&Files.exists(file,LinkOption.NOFOLLOW_LINKS)&&Files.isSameFile(file,tmp))Files.delete(file);if(tmp!=null)Files.deleteIfExists(tmp);}
    }
}
