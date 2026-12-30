package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.security.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.*;
import com.bkanent.customer.security.CustomerAuthorizationIngressFilter;
import com.bkanent.customer.service.impl.CustomerReferenceBridge;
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

/** 真实同 JVM Controller/RPC + 两域 H2；模型、异步调度、网关测试身份受控。不产生真实业务写入。 */
public final class NativeCustomerReferenceMain {
 static ReferenceGateway gateway;static CustomerReferenceBridge customer;static StudioV3IngressFixture f;
 static StudioCustomerReferenceAdapter adapter;static AgentAuthorizationProperties policy;static AuthPermissionRpcService account;
 static StudioConversationIntentGraph intents;static StudioConversationIngress ingress;
 @EnableWebMvc @Configuration(proxyBeanMethods=false)
 @Import(org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration.class)
 static class Routes {
    @Bean org.springframework.web.servlet.config.annotation.WebMvcConfigurer bootJson(com.fasterxml.jackson.databind.ObjectMapper mapper){
        return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer(){
            public void extendMessageConverters(List<org.springframework.http.converter.HttpMessageConverter<?>> all){
                for(var c:all)if(c instanceof org.springframework.http.converter.json.MappingJackson2HttpMessageConverter json)json.setObjectMapper(mapper);
            }};
    }
    @Bean @RequestScope StudioIdentity identity(HttpServletRequest r){return new StudioIdentity(new AgentPrincipalContext(r,account,policy),account,r);}
    @Bean StudioConversationController reads(StudioIdentity identity){return new StudioConversationController(identity,f.conversations);}
    @Bean StudioConversationCommandController writes(StudioIdentity identity){return new StudioConversationCommandController(identity,ingress);}
    @Bean StudioConversationEventController events(StudioIdentity identity){return new StudioConversationEventController(identity,
        new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(new StudioCustomerReadGoalSource(f.db,f.json,adapter))));}
    @Bean StudioExceptionHandler se(){return new StudioExceptionHandler();}
    @Bean AuthzRestExceptionHandler ae(){return new AuthzRestExceptionHandler();}
    @Bean CustomerController profiles(){return customer.profiles();}
    @Bean CustomerPersonRoleController people(){return customer.people();}
    @Bean CustomerBuyerProjectRelationController relations(){return customer.relations();}
 }
 static void filter(org.apache.catalina.Context ctx,Filter filter,String name,String path){
    var def=new FilterDef();def.setFilterName(name);def.setFilter(filter);ctx.addFilterDef(def);
    var map=new FilterMap();map.setFilterName(name);map.addURLPattern(path);ctx.addFilterMap(map);
 }
 public static void main(String[] args)throws Exception{
    Path dir=Path.of(args[0]).toAbsolutePath();
    if(!Files.getPosixFilePermissions(dir).equals(PosixFilePermissions.fromString("rwx------"))||Files.isSymbolicLink(dir))throw new IllegalArgumentException("需要本人私有测试目录");
    gateway=new ReferenceGateway();var keys=Map.of(ReferenceGateway.KEY,ServiceIdentityCrypto.encodePublicKey(gateway.key.getPublic()));
    customer=new CustomerReferenceBridge(keys,com.bkanent.common.customer.StudioCustomerRef.DEFAULT_KEY_ID,gateway.transport);
    f=new StudioV3IngressFixture();intents=new StudioConversationIntentGraph(f.model,f.mapper);
    // 只读回环不模拟业务执行成功；受控调度只提供原 Work/Run 关联，结果必须来自实际 Customer 原域读取。
    var governance=mock(com.bkanent.agent.service.SupervisorGovernanceService.class);
    when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
    f.workspaces.setRunAdmission(mock(com.bkanent.agent.orchestration.SupervisorToolLoopRunner.class),
        mock(com.bkanent.agent.service.SupervisorSessionOwnershipService.class),governance,mock(AgentExecutionBindingCoordinator.class));
    doAnswer(i->{
        com.bkanent.agent.model.distributed.SupervisorTaskRequest req=i.getArgument(0);
        AgentAuthorizationScope.current().requireActor(req.userId());
        return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.requestId(),
                "async-"+f.issued.incrementAndGet(),"ACCEPTED",req.traceId());
    }).when(f.workflows).submitWorkflow(any());
    when(f.model.call(anyList(),anyList())).thenAnswer(i->{List<Message> m=i.getArgument(0);String content=f.mapper.readTree(m.get(1).getText()).path("instruction").asText();
        return new AssistantMessage(switch(content){
            case "查看这位买方的当前档案","查看这位业主的当前档案","查看这条买方楼盘关系当前版本" ->
               "{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"CUSTOMER_REFERENCE_READ\"}";
            default -> "{\"intent\":\"CHAT\",\"selection\":null,\"reply\":\"隔离测试答复\"}";
        });});
    var beans=new DefaultListableBeanFactory();beans.registerSingleton("source",customer.rpc());
    adapter=new StudioCustomerReferenceAdapter(com.bkanent.common.customer.StudioCustomerRef.DEFAULT_KEY_ID,gateway.transport,
        beans.getBeanProvider(CustomerStudioReferenceRpcService.class));
    ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,intents,List.of(adapter));
    policy=new AgentAuthorizationProperties();policy.setEnabled(true);policy.setAuthorityPublicKeys(keys);
    account=mock(AuthPermissionRpcService.class);
    when(account.resolvePrincipal(gateway.token)).thenReturn(new AuthenticatedPrincipal(21L));
    when(account.resolvePrincipal(gateway.other)).thenReturn(new AuthenticatedPrincipal(22L));
    when(account.hasPermission(anyLong(),anyString())).thenAnswer(i->gateway.grants(i.getArgument(0,Long.class)).contains(i.getArgument(1,String.class)));
    beans.registerSingleton("account",account);
    var transport=new AgentRagConsumerProperties();var lease=new AgentRagCredentialLeaseStore(transport,beans.getBeanProvider(AuthPermissionRpcService.class));
    var verifier=new AgentAuthorizationConsumer(policy,new AuthorizationCache(32,1048576,Duration.ofMinutes(1),8),
        new AuthorizationVersionMonitor(users->Map.of(),policy.authorityKeys(),Clock.systemUTC()),Clock.systemUTC());
    beans.registerSingleton("authorization",verifier);
    var tomcat=new Tomcat();tomcat.setBaseDir(dir.resolve("container").toString());tomcat.setPort(0);
    var conn=tomcat.getConnector();conn.setProperty("address","127.0.0.1");var ctx=tomcat.addContext("",dir.toString());
    filter(ctx,new AgentRagCredentialFilter(lease,policy,beans.getBeanProvider(AgentAuthorizationConsumer.class)),"agent","/agent/*");
    filter(ctx,new CustomerAuthorizationIngressFilter(customer.policy),"customer","/customers/*");
    var web=new AnnotationConfigWebApplicationContext();web.register(Routes.class);
    var servlet=Tomcat.addServlet(ctx,"mvc",new DispatcherServlet(web));servlet.setLoadOnStartup(1);ctx.addServletMappingDecoded("/","mvc");
    Path ready=dir.resolve("ready.json");
    try{tomcat.start();gateway.start("http://127.0.0.1:"+conn.getLocalPort());
       var fields=Map.ofEntries(Map.entry("origin",gateway.origin()),Map.entry("token",gateway.token),Map.entry("otherToken",gateway.other),
          Map.entry("revokedToken",gateway.revoked),Map.entry("buyerSourceProfileId",1),Map.entry("ownerSourceProfileId",3),
          Map.entry("relationId",100),Map.entry("relationVersion",1),Map.entry("brokerUserId",21),Map.entry("brokerId",41),
          Map.entry("otherUserId",22),Map.entry("companyId",51),Map.entry("storeId",61));
       Path tmp=Files.createTempFile(dir,"ready-new-",".json",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
       Files.writeString(tmp,f.mapper.writeValueAsString(fields));Files.move(tmp,ready,StandardCopyOption.ATOMIC_MOVE);
       long until=System.nanoTime()+Duration.ofMinutes(12).toNanos();while(Files.exists(ready)&&System.nanoTime()<until)Thread.sleep(250);
    }finally{
       Files.deleteIfExists(ready);gateway.close();
       var facts=new LinkedHashMap<>(customer.witness());facts.put("conversationCount",f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_conversation",Integer.class));
       facts.put("goalCount",f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_customer_goal",Integer.class));
       facts.put("runCount",f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_run",Integer.class));
       facts.put("readPermissionRevoked",gateway.didRevoke.get());
       Files.writeString(dir.resolve("evidence.json"),f.mapper.writeValueAsString(facts));tomcat.stop();tomcat.destroy();web.close();customer.close();
    }
 }
}
