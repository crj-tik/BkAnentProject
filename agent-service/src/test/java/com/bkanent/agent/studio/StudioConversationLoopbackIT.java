package com.bkanent.agent.studio;

import com.bkanent.agent.orchestration.SupervisorModelTurn;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.context.annotation.*;
import org.springframework.web.context.request.*;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 仅测试源码中的回环 HTTP 服务。私有 H2 和合成角色/模型不证明真实 Gateway、外部模型或业务部署。 */
class StudioConversationLoopbackIT {
    @Configuration(proxyBeanMethods=false) @EnableWebMvc
    static class FixtureWeb {
        @Bean StudioV3IngressFixture fixture()throws Exception {
            var f=new StudioV3IngressFixture(true);
            when(f.identity.owner()).thenAnswer(i->{
                var r=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();
                String actual=r.getHeader("Authorization");
                if(!("Bearer "+key).equals(actual))throw new StudioException(org.springframework.http.HttpStatus.UNAUTHORIZED,"AUTH_401","受控测试身份无效");
                return "isolated-a";
            });
            var waiting=new ConcurrentHashMap<String,com.bkanent.agent.model.distributed.SupervisorTaskRequest>();
            doAnswer(i->{
                com.bkanent.agent.model.distributed.SupervisorTaskRequest req=i.getArgument(0);
                int serial=f.issued.incrementAndGet();String run=req.continueRunId()==null?"run-"+serial:req.continueRunId();
                if("查房待补预算".equals(req.userMessage()))waiting.put(run,req);
                if(req.continueRunId()!=null)waiting.remove(run);
                return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(req.sessionId(),run,"async-"+serial,"ACCEPTED","trace-"+serial);
            }).when(f.workflows).submitWorkflow(any());
            when(f.queries.findWorkflow(anyString(),eq("isolated-a"))).thenAnswer(i->{String run=i.getArgument(0);
                var original=waiting.get(run);return original==null?Optional.empty():Optional.of(new com.bkanent.agent.model.distributed.SupervisorWorkflowView(
                     original.sessionId(),run,"fixture","WAITING_USER_INPUT",null,List.of(),List.of(),null,null,null,null));
            });
            when(f.orchestration.originalRequest(anyString())).thenAnswer(i->waiting.get(i.getArgument(0,String.class)));
            when(f.model.call(anyList(),anyList())).thenAnswer(i->{
                List<Message> msgs=i.getArgument(0);String instruction=f.mapper.readTree(msgs.get(1).getText()).path("instruction").asText();
                // 精确匹配仅用于可重复的测试边界；生产意图由 LangGraph 调用实际模型确定。
                return new AssistantMessage(switch(instruction){
                    case "找房","发起访谈","查房待补预算" -> "{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\"}";
                    case "补充预算三百万" -> "{\"intent\":\"WAIT_INPUT\",\"selection\":\"W1\",\"reply\":\"\"}";
                    default -> "{\"intent\":\"CHAT\",\"selection\":null,\"reply\":\"隔离测试答复\"}";
                });
            });
            return f;
        }
        @Bean StudioConversationController reads(StudioV3IngressFixture f){return new StudioConversationController(f.identity,f.conversations);}
        @Bean StudioConversationCommandController writes(StudioV3IngressFixture f){return new StudioConversationCommandController(f.identity,f.ingress);}
        @Bean StudioConversationEventController notices(StudioV3IngressFixture f){return new StudioConversationEventController(f.identity,new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of()));}
        @Bean StudioExceptionHandler errors(){return new StudioExceptionHandler();}
    }
    static String key;
    @Test void nativeHttpAndOptionalBoundedFrontendWindow() throws Exception {
        byte[] material=new byte[32];new SecureRandom().nextBytes(material);key=HexFormat.of().formatHex(material);
        Path base=Files.createTempDirectory("bk-studio-v3-tomcat-");Tomcat server=new Tomcat();server.setBaseDir(base.toString());
        server.setPort(0);var conn=server.getConnector();conn.setProperty("address","127.0.0.1");var ctx=server.addContext("",base.toString());
        var web=new AnnotationConfigWebApplicationContext();web.register(FixtureWeb.class);
        var disp=Tomcat.addServlet(ctx,"m",new DispatcherServlet(web));disp.setLoadOnStartup(1);ctx.addServletMappingDecoded("/","m");
        Path ready=null;
        try{server.start();String origin="http://127.0.0.1:"+conn.getLocalPort();var uri=URI.create(origin+"/agent/studio/v3/conversations");
            HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            assertThat(client.send(HttpRequest.newBuilder(uri).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
            var history=HttpRequest.newBuilder(URI.create(uri+"/legacy:old-own/messages")).header("Authorization","Bearer "+key).GET().build();
            var old=client.send(history,HttpResponse.BodyHandlers.ofString());assertThat(old.statusCode()).isEqualTo(200);
            assertThat(old.body()).contains("old-message","old-run","old-own").doesNotContain("old-secret-message");
            var other=HttpRequest.newBuilder(URI.create(uri+"/legacy:old-other/messages")).header("Authorization","Bearer "+key).GET().build();
            assertThat(client.send(other,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
            var create=HttpRequest.newBuilder(uri).header("Authorization","Bearer "+key).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{\"requestId\":\"native-smoke\"}")).build();
            var response=client.send(create,HttpResponse.BodyHandlers.ofString());assertThat(response.statusCode()).isEqualTo(200);
            String id=web.getBean(StudioV3IngressFixture.class).mapper.readTree(response.body()).at("/data/conversationId").textValue();assertThat(id).isNotBlank();
            var send=HttpRequest.newBuilder(URI.create(uri+"/"+id+"/messages")).header("Authorization","Bearer "+key).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{\"requestId\":\"ask\",\"content\":\"你好\"}")).build();
            assertThat(client.send(send,HttpResponse.BodyHandlers.ofString()).body()).contains("\"intent\":\"CHAT\"");
            // 可选浏览器窗口需显式开启；密钥文件仅本用户可读，结束时删除，不输出密钥到日志。
            String requested=System.getenv("BK_V3_HTTP_FIXTURE_DIR");
            if(requested!=null && !requested.isBlank()){
                Path dir=Path.of(requested).toAbsolutePath().normalize();
                if(!Files.isDirectory(dir)||Files.isSymbolicLink(dir))throw new IllegalArgumentException("测试目录不存在");
                ready=Files.createTempFile(dir,"v3-http-",".json",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                Files.writeString(ready,new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("origin",origin,"token",key)),StandardCharsets.UTF_8);
                long until=System.nanoTime()+TimeUnit.MINUTES.toNanos(10);
                while(Files.exists(ready)&&System.nanoTime()<until)Thread.sleep(300);
            }
        } finally {if(ready!=null)Files.deleteIfExists(ready);key=null;server.stop();server.destroy();web.close();}
    }
}
