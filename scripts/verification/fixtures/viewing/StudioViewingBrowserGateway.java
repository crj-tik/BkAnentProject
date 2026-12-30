package com.bkanent.agent.studio;

import com.sun.net.httpserver.HttpServer;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.databind.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static com.bkanent.agent.studio.StudioViewingComposedAcceptance.*;

/** 短时隔离浏览器桥：真实登录令牌签入、原始请求字节与真领域控制器；仅分类模型由测试控制。 */
final class StudioViewingBrowserGateway {
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final long OWNER=123L,OTHER=124L;
    static void serve(Path ready,Http studio,Http customer,Http listing,AtomicReference<String> decision,String appointment,String temporaryBuyer)throws Exception{
        String token=studio.fx.token(OWNER),outside=studio.fx.token(OTHER);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        // 串行入口固定测试模型归类，不改变生产入口权限或并发语义。
        var executor=Executors.newSingleThreadExecutor();
        server.setExecutor(executor);
        server.createContext("/",exchange->{
            try{
                exchange.getResponseHeaders().set("Cache-Control","no-store");
                String origin=exchange.getRequestHeaders().getFirst("Origin");
                if(origin!=null&&(origin.startsWith("http://127.0.0.1:")||origin.startsWith("http://localhost:"))){
                    exchange.getResponseHeaders().set("Access-Control-Allow-Origin",origin);
                    exchange.getResponseHeaders().set("Access-Control-Allow-Headers","Authorization, Content-Type, Accept");
                    exchange.getResponseHeaders().set("Access-Control-Allow-Methods","GET, POST, OPTIONS");
                }
                String method=exchange.getRequestMethod();if("OPTIONS".equals(method)){exchange.sendResponseHeaders(204,-1);return;}
                String auth=exchange.getRequestHeaders().getFirst("Authorization");
                String bearer=("Bearer "+token).equals(auth)?token:("Bearer "+outside).equals(auth)?outside:null;
                if(bearer==null){exchange.sendResponseHeaders(401,-1);return;}
                var uri=exchange.getRequestURI();String path=uri.getRawPath();
                if("/auth/me".equals(path)&&"GET".equals(method)){
                    byte[] bytes=JSON.writeValueAsBytes(ApiResponse.ok(user(bearer.equals(token)?OWNER:OTHER)));
                    exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);return;
                }
                Http dest=path.startsWith("/agent/studio/")?studio:path.startsWith("/listings/")?listing:path.startsWith("/customers/")?customer:null;
                if(dest==null||!Set.of("GET","POST").contains(method)){exchange.sendResponseHeaders(404,-1);return;}
                byte[] raw=exchange.getRequestBody().readNBytes(65537);
                if(raw.length>65536){exchange.sendResponseHeaders(413,-1);return;}
                if(dest==studio&&"POST".equals(method)&&path.endsWith("/messages")){
                    var request=JSON.readTree(raw);var type=request.at("/businessRefs/0/type").asText();
                    // 测试模型只识别本夹具四类明确目标；生产目标验证仍由实际 ingress 严格核验。
                    if(StudioViewingGoalSource.TYPE.equals(type))decision.set(request.path("content").asText().contains("取消")?StudioViewingGoalSource.GOAL_CANCEL:StudioViewingGoalSource.GOAL_READ);
                    else if(StudioViewingHumanGoalSource.ACTUAL_TYPE.equals(type))decision.set(StudioViewingHumanGoalSource.GOAL_ACTUAL);
                    else if(StudioViewingHumanGoalSource.FEEDBACK_TYPE.equals(type))decision.set(StudioViewingHumanGoalSource.GOAL_FEEDBACK);
                    else {exchange.sendResponseHeaders(422,-1);return;}
                }
                var response=dest.raw(bearer,method,uri.toASCIIString(),raw);
                // 不记录凭据或表单正文；仅隔离原路径与响应状态用于浏览器断点定位。
                System.out.println(method+" "+path+" "+response.getStatus());
                byte[] bytes=response.getContentAsByteArray();
                exchange.getResponseHeaders().set("Content-Type",Optional.ofNullable(response.getContentType()).orElse("application/json"));
                exchange.sendResponseHeaders(response.getStatus(),bytes.length);exchange.getResponseBody().write(bytes);
            }catch(Exception e){e.printStackTrace(System.err);try{exchange.sendResponseHeaders(503,-1);}catch(Exception ignored){}}
            finally{exchange.close();}
        });
        server.start();
        try{
            var data=new LinkedHashMap<String,Object>();
            data.put("origin","http://127.0.0.1:"+server.getAddress().getPort());data.put("token",token);data.put("outsideToken",outside);data.put("user",user(OWNER));
            data.put("appointmentId",appointment);data.put("appointmentListingId",77);data.put("appointmentRef","FORMAL:77:"+appointment);
            data.put("formalBuyerId",9);data.put("formalInquiryId",111);data.put("formalListingId",77);
            data.put("temporaryBuyerRef",temporaryBuyer);data.put("temporaryListingId",88);data.put("temporaryListingVersion",6);
            data.put("occurredAt",Instant.now().minusSeconds(180).truncatedTo(ChronoUnit.MILLIS).toString());
            data.put("expiresAt",Instant.now().plusSeconds(540).toString());data.put("pid",ProcessHandle.current().pid());
            Files.createDirectories(ready.toAbsolutePath().getParent());Path tmp=Files.createTempFile(ready.toAbsolutePath().getParent(),"viewing-ready-",".json");
            try{Files.setPosixFilePermissions(tmp,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));}catch(UnsupportedOperationException ignored){}
            Files.writeString(tmp,JSON.writeValueAsString(data));Files.move(tmp,ready,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            System.out.println("VIEWING_V3_LOOPBACK_READY (isolated synthetic fixture)");
            new CountDownLatch(1).await(540,TimeUnit.SECONDS);
        }finally{server.stop(0);executor.shutdownNow();}
    }
    private static Map<String,Object> user(long actor){return Map.of("userId",actor,"username","synthetic_"+actor,"displayName","合成经纪人"+actor,"roleCode","BROKER","roleName","经纪人","tenantCode","test");}
}
