import com.bkanent.common.authz.HrHandoffIngress;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;

/** 通过真实已有 Gateway 路由发合成签名请求；不访问 HR 或任意外部端口。 */
public final class PackagedHrIngressRebuildProbe {
    private static final String PATH=HrHandoffIngress.PATH;
    private static final UUID MOVE=UUID.fromString("0d000000-0000-4000-8000-000000000047");
    private static final UUID EXIT=UUID.fromString("0d000000-0000-4000-8000-000000000048");
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
            .proxy(new ProxySelector() {
                @Override public List<Proxy> select(URI ignored) { return List.of(Proxy.NO_PROXY); }
                @Override public void connectFailed(URI uri,SocketAddress sa,java.io.IOException err) { }
            }).build();
    public static void main(String[] a) throws Exception {
        if (a.length!=6 || NetworkInterface.networkInterfaces().anyMatch(n->!"lo".equals(n.getName()))
                || !Set.of("disabled","warm","cold").contains(a[2])) throw new IllegalArgumentException("仅限确切回环演习");
        int gateway=port(a[0]), marketing=port(a[1]);
        boolean disabled="disabled".equals(a[2]);
        waitGet(marketing,"/marketing/health",200);
        waitGet(gateway,PATH,disabled?404:403);
        PrivateKey good=ServiceIdentityCrypto.loadPrivateKey(Path.of(a[3]));
        PrivateKey bad=ServiceIdentityCrypto.loadPrivateKey(Path.of(a[4]));
        var move=new HrHandoffIngress.Request(MOVE,HrHandoffIngress.Kind.TRANSFER,103,105,"隔离合成调店发起");
        var exit=new HrHandoffIngress.Request(EXIT,HrHandoffIngress.Kind.RESIGNATION,104,105,"隔离合成离职发起");
        if (disabled) {
            send(gateway,PATH,wire(move,good,0),null,404,null);
            send(marketing,PATH,wire(move,good,0),null,404,null);
            System.out.println("HR_REBUILD_NATIVE_GATEWAY_AND_MARKETING_DEFAULT_OFF_OK");
        } else if ("warm".equals(a[2])) {
            send(gateway,PATH,wire(move,bad,0),null,403,"PERMISSION_DENIED");
            send(marketing,PATH,wire(move,bad,0),null,403,"PERMISSION_DENIED");
            send(gateway,PATH,wire(move,good,-90),null,403,"PERMISSION_DENIED");
            send(gateway,PATH+"?actor=103",wire(move,good,0),null,403,"PERMISSION_DENIED");
            send(gateway,PATH,wire(move,good,0),"Bearer synthetic",403,"PERMISSION_DENIED");
            var signed=wire(move,good,0);
            String first=send(gateway,PATH,signed,null,202,null);
            send(gateway,PATH,signed,null,409,"REPLAY_DETECTED");
            if (!first.equals(send(gateway,PATH,wire(move,good,0),null,202,null))) throw new IllegalStateException("业务键重放不得换案");
            send(gateway,PATH,wire(new HrHandoffIngress.Request(MOVE,move.kind(),103,105,"冲突合成理由"),good,0),null,409,"CONTEXT_CONFLICT");
            String second=send(gateway,PATH,wire(exit,good,0),null,202,null);
            if(first.equals(second)) throw new IllegalStateException("不同业务键不得成为同案");
            Files.write(Path.of(a[5]),List.of(first,second),StandardOpenOption.CREATE_NEW);
            System.out.println("HR_REBUILD_NATIVE_SIGNED_HR_BOTH_TYPES_SCOPE_REPLAY_ONLY_PENDING_OK");
        } else {
            var before=Files.readAllLines(Path.of(a[5]));
            if (!before.equals(List.of(send(gateway,PATH,wire(move,good,0),null,202,null),send(gateway,PATH,wire(exit,good,0),null,202,null))))
                throw new IllegalStateException("冷读业务键不得换案");
            if (get(gateway,PATH).statusCode()!=403) throw new IllegalStateException("仅 HR 发起，不能读案");
            System.out.println("HR_REBUILD_NATIVE_COLD_GATEWAY_REPLAY_SAME_PENDING_OK");
        }
    }
    private static int port(String raw) { int n=Integer.parseInt(raw);if(n<1||n>65535)throw new IllegalArgumentException();return n; }
    private static URI url(int port,String path) {return URI.create("http://127.0.0.1:"+port+path);}
    private static byte[] wire(HrHandoffIngress.Request r,PrivateKey k,int shift) {
        byte[] nonce=new byte[32];new SecureRandom().nextBytes(nonce);long now=Instant.now().getEpochSecond()+shift;
        return HrHandoffIngress.sign(r,"hr-fixture-key",Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),now,now+30,k).wire();
    }
    private static HttpResponse<String> get(int port,String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(url(port,path)).timeout(Duration.ofSeconds(4)).GET().build(),HttpResponse.BodyHandlers.ofString());
    }
    private static void waitGet(int port,String path,int status) throws Exception {
        var until=Instant.now().plusSeconds(150);
        while(Instant.now().isBefore(until)) {
            try {if(get(port,path).statusCode()==status) return;} catch(java.io.IOException ignored) { }
            Thread.sleep(250);
        }
        throw new IllegalStateException("等待隔离服务 HTTP 就绪超时");
    }
    private static String send(int port,String path,byte[] bytes,String bearer,int expected,String code) throws Exception {
        var req=HttpRequest.newBuilder(url(port,path)).timeout(Duration.ofSeconds(9)).header("Content-Type","text/plain");
        if (bearer!=null) req.header("Authorization",bearer);
        var answer=HTTP.send(req.POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),HttpResponse.BodyHandlers.ofString());
        if(answer.statusCode()!=expected) throw new IllegalStateException("隔离 HR HTTP 状态与预期不符："+answer.statusCode()+" / "+expected);
        if (code!=null && !code.equals(JSON.readTree(answer.body()).path("code").asText())) throw new IllegalStateException("隔离 HR 错误来源不符");
        if (expected!=202) return "";
        var result=JSON.readTree(answer.body());
        if (!result.path("success").asBoolean() || !"PENDING_SOURCE_VERIFICATION".equals(result.at("/data/state").asText()))
            throw new IllegalStateException("受理只应是待核案");
        return UUID.fromString(result.at("/data/caseRef").asText()).toString();
    }
}
