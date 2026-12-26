package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 一次性回环原生夹具。操作真实专项配置/审计，执行业务身份一律走真实 Gateway 登录。 */
public final class PackagedHrFullFixture {
    private static final Base64.Encoder B64=Base64.getUrlEncoder().withoutPadding();
    public static void main(String[] args)throws Exception{
        if((args.length!=2 && !((args.length==7||args.length==8) && "root-media".equals(args[0])))||NetworkInterface.networkInterfaces().anyMatch(n->!"lo".equals(n.getName())))throw new IllegalArgumentException("仅限单栈回环");
        var w=Path.of(args[1]).toRealPath();
        if(!Files.isRegularFile(w.resolve("hr-full-isolated")))throw new IllegalArgumentException("拒无本轮隔离标识");
        switch(args[0]){
            case "marketing-ddl" -> marketingDdl(w);
            case "scope" -> setupScope(w);
            case "trigger" -> trigger(w,false);
            case "trigger-successor" -> trigger(w,true);
            case "root-media" -> {
                String actor=args.length==7?"103":args[7];
                // 容量场景只允许当前双标记和原合成作者，不进入其他共享作品脚本分支。
                boolean capacity=Files.isRegularFile(w.resolve("customer-role111-native"))
                    &&Files.isRegularFile(w.resolve("customer-role111-capacity-native"))
                    &&"103".equals(actor);
                if(!Files.isRegularFile(w.resolve("hr-shared-root"))&&!capacity)
                    throw new IllegalArgumentException("缺当次隔离作品标记");
                var fact=new com.bkanent.common.model.MediaImageFact(args[4],args[5],1,args[6]);
                if(!"103".equals(actor)&&!(actor.equals("216")&&(Files.isRegularFile(w.resolve("hr-multimember"))
                        ||Files.isRegularFile(w.resolve("hr-legacy-work-grant"))))
                        &&!(actor.equals("214")&&Files.isRegularFile(w.resolve("hr-site-display"))))
                    throw new IllegalArgumentException("非当次合成原件作者");
                var evidence=new com.bkanent.common.model.MediaImageEvidence(args[2],actor,Long.parseLong(args[3]),
                    Instant.now().toEpochMilli(),fact,"hr-shared-root-media",null)
                    .sign(ServiceIdentityCrypto.loadPrivateKey(w.resolve("hr-shared-root-media.pem")));
                System.out.print(new ObjectMapper().writeValueAsString(evidence));
            }
            default -> throw new IllegalArgumentException("未知隔离阶段");
        }
    }
    private static JdbcTemplate sql(Path w,String database,String username,String pw)throws Exception{
        int port=Integer.parseInt(Files.readString(w.resolve("hr-full-db-port")).strip());
        if(port<1024||port>65535||!(database.equals("bk_auth")||database.equals("bk_marketing")))throw new IllegalArgumentException("非法隔离数据库");
        return new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/"+database+
              "?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
              username,Files.readString(w.resolve(pw)).strip()));
    }
    private static void marketingDdl(Path w)throws Exception{
        var jdbc=sql(w,"bk_marketing","root","hr-full-mysql-setup-secret");
        if(!Integer.valueOf(0).equals(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_handoff_request",Integer.class)))
            throw new IllegalStateException("只在新空隔离库安装精确原生围栏");
        var method=Class.forName("com.bkanent.marketing.handoff.MarketingHrPrivateOnlyScope").getDeclaredMethod("isolatedDdl",boolean.class,boolean.class);
        method.setAccessible(true);
        var guards=(List<?>)method.invoke(null,Files.isRegularFile(w.resolve("hr-full-linked")),Files.isRegularFile(w.resolve("hr-completed-trade-continuation")));
        // 受管迁移已建空表；以下只安装隔离专用围栏，不用安装器按业务写入或授予运行账号 DDL。
        if(guards.isEmpty()||!guards.get(0).toString().stripLeading().startsWith("CREATE TABLE marketing_hr_private_scope_fence")
                ||!Integer.valueOf(0).equals(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_private_scope_fence",Integer.class)))
            throw new IllegalStateException("隔离营销围栏的受管空表未就绪");
        for(var ddl:guards.subList(1,guards.size()))jdbc.execute((String)ddl);
        // 不发布 SQL、钥匙或具体动作记录。
        System.out.println("HR_FORMAL_NATIVE_MARKETING_FENCE_INSTALLED");
    }
    private static void setupScope(Path w)throws Exception{
        var jdbc=sql(w,"bk_auth","bk_sale_auth_app","hr-full-auth-db-secret");
        var repo=new AuthorizationRepository(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),true);
        var clock=Clock.systemUTC();
        var authority=ServiceIdentityCrypto.loadPrivateKey(w.resolve("auth.pem"));
        var verify=ServiceIdentityCrypto.decodePublicKey(Files.readString(w.resolve("auth.pub")).strip());
        var admin=new HandoffFinalizeScopeMaintenance(repo,clock);
        var now=clock.instant();long epoch=now.getEpochSecond();var range=new HandoffFinalizeScopeMaintenance.Range(213,50,891,881,1881,1,epoch-2,epoch+900,0);
        HandoffFinalizeScopeMaintenance.Request proposed;
        try(var request=ingress(repo,authority,verify,101,now,List.of("auth.users.manage",HandoffFinalizeScopeMaintenance.CONFIG))){
            proposed=admin.configure(UUID.randomUUID(),range);
            if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_handoff_finalize_scope_grant",Integer.class)!=0)
                throw new IllegalStateException("单人配置不得生效");
        }
        try(var request=ingress(repo,authority,verify,212,clock.instant(),List.of(HandoffFinalizeScopeMaintenance.REVIEW))){
            var reviewed=admin.confirm(proposed.id(),proposed.version(),proposed.digest(),UUID.randomUUID());
            if(!Long.valueOf(212).equals(reviewed.reviewedBy()))throw new IllegalStateException("缺独立授权审核");
        }
        System.out.println("HR_FORMAL_NATIVE_AUDITED_SCOPE_DUAL_CONTROL_FIXTURE_OK");
    }
    private static AuthzRequestScope.Scope ingress(AuthorizationRepository repo,PrivateKey key,PublicKey verifier,long actor,Instant now,List<String> ops){
        var s=repo.snapshot(actor,now).orElseThrow();if(!s.permissions().containsAll(ops)||!"ACTIVE".equals(s.status()))throw new IllegalStateException("合成角色无有效专项");
        if(!Long.valueOf(50).equals(s.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))||(actor==101&&!s.businessAdmin()))throw new IllegalStateException("隔离配置人真实公司/管理员身份不完整");
        long t=now.getEpochSecond();String token=UUID.randomUUID().toString(),kid="auth-rehearsal",name=Long.toString(actor);
        String route="/auth/authorization",digest=AuthzCanonicalHash.bodyHash(new byte[0]);byte[] n=new byte[32];new SecureRandom().nextBytes(n);
        var rb=new RequestBinding("gateway","auth-service","POST",route,route,List.of(),UUID.randomUUID().toString(),null,null,digest,digest,B64.encodeToString(n),t,t+20);
        var signed=AuthzSignature.sign(new AuthorizationSnapshot(name,s.permissionRevision(),s.catalogVersion(),s.businessAdmin(),
            s.permissions(),null,s.businessIdentities(),AuthzContract.ALGORITHM,kid,null),key);
        var h=AuthzCanonicalHash.snapshotHash(signed);
        var c=AuthzSignature.sign(new AuthorizationContext(name,s.permissionRevision(),s.credentialEpoch(),h,ops,"auth-service",
            rb.requestId(),null,null,rb.policyDigest(),AuthzCanonicalHash.resolveRequestHash(token,rb),rb.nonce(),
            t,t+19,t+20,s.businessIdentities(),AuthzContract.ALGORITHM,kid,null),key);
        var f=AuthzSignature.sign(new AuthzFreshness(name,s.permissionRevision(),s.credentialEpoch(),AuthorizationStatus.ACTIVE,h,t,t+15,rb.nonce(),
            AuthzContract.ALGORITHM,kid,null),key);
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(signed,c,f),rb,token,"auth-service","POST",route,null,new byte[0],Map.of(kid,verifier),now);
    }
    private static void trigger(Path w,boolean successor)throws Exception{
        if(successor && !Files.isRegularFile(w.resolve("hr-full-successor-reuse")))throw new IllegalArgumentException("缺合成复用标识");
        var port=Integer.parseInt(Files.readString(w.resolve("hr-full-gateway-port")).strip());
        if(port<1024||port>65535)throw new IllegalArgumentException("非法隔离网关");
        var businessKey=successor?"ordinary-new-forward-case-4.7":"one-isolated-forward-case-4.7";
        var body=new HrHandoffIngress.Request(UUID.nameUUIDFromBytes(businessKey.getBytes(StandardCharsets.US_ASCII)),
            HrHandoffIngress.Kind.TRANSFER,successor?105:103,successor?236:105,"隔离合成业务交接");
        var k=ServiceIdentityCrypto.loadPrivateKey(w.resolve("hr-fixture.pem"));byte[] n=new byte[32];new SecureRandom().nextBytes(n);
        long now=Instant.now().getEpochSecond();
        var wire=HrHandoffIngress.sign(body,"hr-fixture-key",B64.encodeToString(n),now,now+25,k).wire();
        var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).proxy(new ProxySelector(){
            @Override public List<Proxy> select(URI ignored){return List.of(Proxy.NO_PROXY);}
            @Override public void connectFailed(URI ignored,SocketAddress x,java.io.IOException e){}
        }).build();
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+HrHandoffIngress.PATH))
                .timeout(Duration.ofSeconds(8)).header("Content-Type","text/plain").POST(HttpRequest.BodyPublishers.ofByteArray(wire)).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=202)throw new IllegalStateException("真实 HR 发起预期202，实际 "+response.statusCode());
        var answer=new ObjectMapper().readTree(response.body()).path("data");
        if(!"PENDING_SOURCE_VERIFICATION".equals(answer.path("state").textValue()))throw new IllegalStateException("HR 发起不能冒充业务办结");
        Files.writeString(w.resolve(successor?"hr-full-successor-case-ref":"hr-full-one-case-ref"),UUID.fromString(answer.path("caseRef").asText()).toString(),StandardOpenOption.CREATE_NEW);
    }
}
