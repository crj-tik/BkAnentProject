package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.security.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.rag.*;
import com.bkanent.listing.controller.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.*;
import org.springframework.web.context.annotation.RequestScope;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.ai.chat.messages.*;
import static org.mockito.Mockito.*;

/** 仅供原生前端联验。Tomcat 注册原 Controller/Filter；业务 RPC 在同 JVM 内按原提供者直调。 */
public final class NativeListingMain {
    static TestGateway gateway;static ListingBridge listing;static StudioV3IngressFixture f;
    static StudioManagedListingAdapter adapter;static AgentAuthorizationProperties policy;
    static AgentRagCredentialLeaseStore lease;static StudioListingSubmissionExecution execution;
    static final java.util.concurrent.ExecutorService worker=java.util.concurrent.Executors.newSingleThreadExecutor();
    static ListingGraphRunFixture graph;
    static BoundRunFixture runs;static AuthPermissionRpcService account;static StudioConversationIntentGraph intents;
    @EnableWebMvc @Configuration(proxyBeanMethods=false)
    @Import(org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration.class)
    static class Routes {
        // 回环只装原 MVC 控制器；JSON 显式取本项目 Spring Boot 自动配置，避免裸 MVC 把 Instant 写成秒数。
        @Bean org.springframework.web.servlet.config.annotation.WebMvcConfigurer bootJson(com.fasterxml.jackson.databind.ObjectMapper bootMapper){
            return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer(){
                public void extendMessageConverters(List<org.springframework.http.converter.HttpMessageConverter<?>> all){
                    for(var c:all)if(c instanceof org.springframework.http.converter.json.MappingJackson2HttpMessageConverter json)json.setObjectMapper(bootMapper);
                }
            };
        }
        @Bean @RequestScope StudioIdentity identity(HttpServletRequest req){
            return new StudioIdentity(new AgentPrincipalContext(req,account,policy),account,req);
        }
        @Bean StudioConversationController reads(StudioIdentity identity){return new StudioConversationController(identity,f.conversations);}
        @Bean StudioConversationCommandController writes(StudioIdentity identity){var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,intents,List.of(adapter));ingress.bindListingSubmission(execution);return new StudioConversationCommandController(identity,ingress);}
        @Bean StudioConversationEventController events(StudioIdentity identity){return new StudioConversationEventController(identity,new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(new StudioManagedListingGoalSource(f.db,f.json,adapter),execution)));}
        @Bean StudioExceptionHandler se(){return new StudioExceptionHandler();}
        @Bean ListingRagExceptionHandler le(){return new ListingRagExceptionHandler();}
        @Bean AuthzRestExceptionHandler ae(){return new AuthzRestExceptionHandler();}
        @Bean ListingController listings(){return listing.listings();}
        @Bean ListingApplicationController applications(){return listing.applications();}
        @Bean ListingApplicationQueueController reviewQueue(){return listing.queue();}
    }
    static void filter(org.apache.catalina.Context ctx,Filter filter,String name,String path){
        var def=new FilterDef();def.setFilterName(name);def.setFilter(filter);ctx.addFilterDef(def);
        var mapping=new FilterMap();mapping.setFilterName(name);mapping.addURLPattern(path);ctx.addFilterMap(mapping);
    }
    public static void main(String[] args)throws Exception{
        Path dir=Path.of(args[0]).toAbsolutePath(),repo=Path.of(args[1]).toAbsolutePath();
        if(!Files.getPosixFilePermissions(dir).equals(PosixFilePermissions.fromString("rwx------"))||Files.isSymbolicLink(dir))throw new IllegalArgumentException("需要本人私有测试目录");
        gateway=new TestGateway();listing=new ListingBridge();listing.init(repo,gateway.key.getPublic(),gateway.transport);
        var seed=listing.manualSeed();
        f=new StudioV3IngressFixture();intents=new StudioConversationIntentGraph(f.model,f.mapper);
        when(f.model.call(anyList(),anyList())).thenAnswer(i->{List<Message> m=i.getArgument(0);String content=f.mapper.readTree(m.get(1).getText()).path("instruction").asText();
            return new AssistantMessage(switch(content){
                case "请核对这套房源的当前管理状态" -> "{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"reference\":\"这套房源\",\"goalEvidence\":\"MANAGED_LISTING_STATUS\"}";
                case "请处理下一个尚未明确的工作" -> "{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":null}";
                case "具体要求还没有确认" -> "{\"intent\":\"WAIT_INPUT\",\"selection\":null,\"reply\":\"\"}";
                case "在原工作开始下一轮尚未明确的事项" -> "{\"intent\":\"NEW_RUN\",\"selection\":null,\"reply\":\"\"}";
                case "请为这套房源申请上架" -> "{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"reference\":\"这套房源\",\"goalEvidence\":\"LISTING_APPLICATION_SUBMIT\"}";
                default -> "{\"intent\":\"CHAT\",\"selection\":null,\"reply\":\"隔离测试答复\"}";
            });});
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("source",listing.provider);
        var transport=new AgentRagConsumerProperties();transport.setSigningSecret(gateway.transport);transport.setKeyId("local-test-agent");
        adapter=new StudioManagedListingAdapter(transport,beans.getBeanProvider(ListingBusinessSourceRpcService.class));
        policy=new AgentAuthorizationProperties();policy.setEnabled(true);policy.setAuthorityPublicKeys(Map.of("local-test-auth",ServiceIdentityCrypto.encodePublicKey(gateway.key.getPublic())));
        account=mock(AuthPermissionRpcService.class);
        when(account.resolvePrincipal(gateway.auth.token())).thenReturn(new AuthenticatedPrincipal(123L));when(account.resolvePrincipal(gateway.reviewerAccess)).thenReturn(new AuthenticatedPrincipal(456L));
        when(account.hasPermission(anyLong(),anyString())).thenAnswer(i->{long user=i.getArgument(0);return (user==123?TestGateway.BROKER:user==456?TestGateway.REVIEWER:List.of()).contains(i.getArgument(1,String.class));});
        beans.registerSingleton("account",account);
        lease=new AgentRagCredentialLeaseStore(transport,beans.getBeanProvider(AuthPermissionRpcService.class));
        var verifier=new AgentAuthorizationConsumer(policy,new AuthorizationCache(32,1_048_576,Duration.ofMinutes(1),8),new AuthorizationVersionMonitor(users->Map.of(),policy.authorityKeys(),Clock.systemUTC()),Clock.systemUTC());beans.registerSingleton("authorization",verifier);
        runs=new BoundRunFixture(f,gateway,beans,policy,repo);
        Path keyFile=Files.createTempFile(dir,"agent-",".pem",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(keyFile,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(gateway.agentPair.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
        policy.setPrivateKeyPath(keyFile.toString());policy.setPublicKey(ServiceIdentityCrypto.encodePublicKey(gateway.agentPair.getPublic()));
        execution=new StudioListingSubmissionExecution(f.db,f.json,new StudioListingSubmissionTransport(policy,transport,beans.getBeanProvider(AuthAuthorizationRpcService.class),beans.getBeanProvider(ListingBusinessSourceRpcService.class),runs.store));
        if(Boolean.getBoolean("bkListingGraph.enabled"))graph=new ListingGraphRunFixture(f,runs,verifier,policy,transport,repo);
        var tomcat=new Tomcat();tomcat.setBaseDir(dir.resolve("container").toString());tomcat.setPort(0);
        var conn=tomcat.getConnector();conn.setProperty("address","127.0.0.1");var ctx=tomcat.addContext("",dir.toString());
        filter(ctx,new AgentRagCredentialFilter(lease,policy,beans.getBeanProvider(AgentAuthorizationConsumer.class)),"agent","/agent/*");
        filter(ctx,new ListingAuthorizationIngressFilter(listing.policy),"listing","/listings/*");
        var web=new AnnotationConfigWebApplicationContext();web.register(Routes.class);if(graph!=null)web.register(ListingGraphRunFixture.GraphRoutes.class);
        var servlet=Tomcat.addServlet(ctx,"mvc",new DispatcherServlet(web));servlet.setLoadOnStartup(1);ctx.addServletMappingDecoded("/","mvc");Path ready=dir.resolve("ready.json");
        try{tomcat.start();gateway.start("http://127.0.0.1:"+conn.getLocalPort());
            Path staging=Files.createTempFile(dir,"ready-new-",".json",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(staging,f.mapper.writeValueAsString(Map.ofEntries(Map.entry("origin",gateway.origin()),Map.entry("graphMode",Boolean.getBoolean("bkListingGraph.governance")?"governance":Boolean.getBoolean("bkListingGraph.enabled")?"direct":"basic"),Map.entry("customerSelectionMode","synthetic"),Map.entry("revokedToken",gateway.revoked),Map.entry("token",gateway.token),Map.entry("reviewerToken",gateway.reviewer),
                Map.entry("brokerUserId",123),Map.entry("brokerId",41),Map.entry("reviewerUserId",456),Map.entry("ownerProfileId",901),Map.entry("companyId",100),Map.entry("storeId",900),
                Map.entry("deniedListingId",seed.path("id").asLong()),Map.entry("deniedListingVersion",seed.path("version").asLong()),Map.entry("listingId",seed.path("id").asLong()),Map.entry("version",seed.path("version").asLong()))));
            Files.move(staging,ready,StandardCopyOption.ATOMIC_MOVE);long until=System.nanoTime()+Duration.ofMinutes(12).toNanos();
            while(Files.exists(ready)&&System.nanoTime()<until)Thread.sleep(250);
        }finally{Files.deleteIfExists(ready);gateway.close();worker.shutdownNow();Files.deleteIfExists(keyFile);
            var evidence=new LinkedHashMap<String,Object>(listing.witness(seed.path("id").asLong()));
            if(graph!=null){evidence.put("supervisor",graph.witness());graph.close();}
            Files.writeString(dir.resolve("evidence.json"),f.mapper.writeValueAsString(evidence));tomcat.stop();tomcat.destroy();web.close();listing.rehearsal.close();}
    }
}
