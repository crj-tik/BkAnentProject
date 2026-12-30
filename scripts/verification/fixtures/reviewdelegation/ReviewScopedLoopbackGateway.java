package com.bkanent.agent.studio;

import com.sun.net.httpserver.HttpServer;
import com.bkanent.common.model.ApiResponse;
import java.net.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static com.bkanent.agent.studio.ReviewScopedComposedAcceptance.*;

/** 隔离环回桥：真实短期合成登录票，经真实 Auth 重签原始字节，再交给原业务 HTTP 控制器。 */
final class ReviewScopedLoopbackGateway {
    private record Principal(long actor,String token){}
    static void serve(Path ready,Http studio,Http platform,String review,long version,long ownerActor,String month,long store)throws Exception{
        Map<String,Principal> tokens=new HashMap<>();
        for(long actor:List.of(MANAGER,MANAGER2,OWNER,OUTSIDE)){String token=studio.fx.token(actor);tokens.put(token,new Principal(actor,token));}
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var executor=Executors.newFixedThreadPool(3);
        server.createContext("/",exchange->{
            try{
                exchange.getResponseHeaders().set("Cache-Control","no-store");
                var origin=exchange.getRequestHeaders().getFirst("Origin");
                if(origin!=null&&(origin.startsWith("http://127.0.0.1:")||origin.startsWith("http://localhost:"))){
                    exchange.getResponseHeaders().set("Access-Control-Allow-Origin",origin);
                    exchange.getResponseHeaders().set("Access-Control-Allow-Headers","Authorization, Content-Type, Accept");
                    exchange.getResponseHeaders().set("Access-Control-Allow-Methods","GET, POST, OPTIONS");
                }
                if("OPTIONS".equals(exchange.getRequestMethod())){exchange.sendResponseHeaders(204,-1);return;}
                String auth=exchange.getRequestHeaders().getFirst("Authorization");
                Principal who=auth!=null&&auth.startsWith("Bearer ")?tokens.get(auth.substring(7)):null;
                if(who==null){exchange.sendResponseHeaders(401,-1);return;}
                var u=exchange.getRequestURI();String path=u.getRawPath();
                if("/auth/me".equals(path)&&"GET".equals(exchange.getRequestMethod())){
                    // 仅测试应用外壳：已校验本轮真实令牌，业务权限全部由下游真实 Auth/能力目录决定。
                    byte[] b=JSON.writeValueAsBytes(ApiResponse.ok(user(who.actor)));
                    exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,b.length);exchange.getResponseBody().write(b);return;
                }
                Http destination=path.startsWith("/agent/studio/")?studio:path.equals(BASE)||path.startsWith(BASE+"/")?platform:null;
                if(destination==null||!Set.of("GET","POST").contains(exchange.getRequestMethod())){exchange.sendResponseHeaders(404,-1);return;}
                byte[] raw=exchange.getRequestBody().readNBytes(65537);
                if(raw.length>65536){exchange.sendResponseHeaders(413,-1);return;}
                var response=destination.raw(who.actor,who.token,exchange.getRequestMethod(),u.toASCIIString(),raw);
                byte[] bytes=response.getContentAsByteArray();
                exchange.getResponseHeaders().set("Content-Type",Optional.ofNullable(response.getContentType()).orElse("application/json"));
                exchange.sendResponseHeaders(response.getStatus(),bytes.length);exchange.getResponseBody().write(bytes);
            }catch(Exception unavailable){
                try{exchange.sendResponseHeaders(503,-1);}catch(Exception ignored){}
            }finally{exchange.close();}
        });
        server.setExecutor(executor);server.start();
        try{
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("origin","http://127.0.0.1:"+server.getAddress().getPort());
            for(var who:tokens.values()){
                String label=who.actor==MANAGER?"token":who.actor==MANAGER2?"manager2Token":who.actor==OUTSIDE?"outsideToken":"ownerToken";
                result.put(label,who.token);
            }
            result.put("user",user(MANAGER));result.put("managerActorId",MANAGER);result.put("ownerActorId",ownerActor);
            result.put("reviewId",review);result.put("matterVersion",version);result.put("month",month);result.put("storeId",store);
            result.put("expiresAt",Instant.now().plusSeconds(540).toString());result.put("pid",ProcessHandle.current().pid());
            Files.createDirectories(ready.toAbsolutePath().getParent());
            Path temp=Files.createTempFile(ready.toAbsolutePath().getParent(),"review-ready-",".json");
            try{Files.setPosixFilePermissions(temp,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));}catch(UnsupportedOperationException ignored){}
            Files.writeString(temp,JSON.writeValueAsString(result));Files.move(temp,ready,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            System.out.println("REVIEW_V3_LOOPBACK_READY (isolated synthetic fixture)");
            new CountDownLatch(1).await(540,TimeUnit.SECONDS);
        }finally{server.stop(0);executor.shutdownNow();}
    }
    private static Map<String,Object> user(long actor){return Map.of("userId",actor,"username","synthetic_"+actor,"displayName","合成经办"+actor,
            "roleCode","MANAGER","roleName","隔离测试角色","tenantCode","test");}
}
