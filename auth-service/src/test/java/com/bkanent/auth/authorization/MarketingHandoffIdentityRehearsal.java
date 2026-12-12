package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.MarketingHandoffIdentityRpc;
import com.bkanent.common.authz.MarketingHandoffOperations;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.MarketingHandoffIdentityCommand;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.util.Base64;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.Map;
import java.util.Set;

/** 合成隔离验收进程；签名夹具留在标准流，显式演习模式才允许环回 Dubbo。 */
public final class MarketingHandoffIdentityRehearsal {
    public static void main(String[] args) throws Exception {
        var wire = System.out;
        System.setOut(System.err);
        var mockAuth = new MarketingHandoffIdentityQueryTest();
        mockAuth.setup();
        boolean nativeRpc = args.length == 2 && "trade-receipt-loopback".equals(args[1]);
        boolean trade = nativeRpc || args.length == 2 && "trade-receipt".equals(args[1]);
        if (trade) mockAuth.prepareTradeReceiptFixture();
        var issuer = mockAuth.rehearsalIssuer();
        var receiptKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var admission = new MarketingHandoffIdentityAdmission(mockAuth.rehearsalRepository(),
                Map.of("test-handoff-signer", issuer.getPublic()),
                Map.of("marketing-rehearsal", ServiceIdentityCrypto.decodePublicKey(args[0])),
                Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY), Clock.systemUTC());
        var json = new ObjectMapper().findAndRegisterModules();
        if (nativeRpc) {
            try (var rpc = openRpc(mockAuth, args[0])) {
                wire.println(json.writeValueAsString(Map.of("ingressKey", ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()),
                        "receiptKey", ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()), "rpcPort", rpc.port())));
                run(mockAuth, trade, true, admission, receiptKey, json, wire);
            }
        } else {
            wire.println(json.writeValueAsString(Map.of("ingressKey", ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()),
                    "receiptKey", ServiceIdentityCrypto.encodePublicKey(receiptKey.getPublic()))));
            run(mockAuth, trade, false, admission, receiptKey, json, wire);
        }
    }

    private static void run(MarketingHandoffIdentityQueryTest mockAuth, boolean trade, boolean nativeRpc,
                            MarketingHandoffIdentityAdmission admission, java.security.KeyPair receiptKey,
                            ObjectMapper json, java.io.PrintStream wire) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = input.readLine()) != null;) {
            var request = json.readTree(line);
            Object result;
            try {
                result = switch (request.path("op").asText()) {
                    case "ingress" -> mockAuth.rehearsalIngress(
                            json.treeToValue(request.get("command"), MarketingHandoffIdentityCommand.class));
                    case "check" -> {
                        if (nativeRpc) throw new AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
                        yield admission.checkAndIssue(
                            json.treeToValue(request.get("command"), MarketingHandoffIdentityCommand.class),
                            json.treeToValue(request.get("binding"), RequestBinding.class),
                            request.get("digest").asText(), json.treeToValue(request.get("ingress"), AuthzResponse.class),
                            json.treeToValue(request.get("proof"), CallerProof.class),
                            "auth-receipt-rehearsal", receiptKey.getPrivate());
                    }
                    case "trade-proof" -> {
                        if (!trade) throw new IllegalArgumentException("未启用隔离签收验收");
                        yield mockAuth.rehearsalTradeProof(request.path("user").longValue(),
                                request.path("operation").textValue(), request.path("body").binaryValue(),
                                request.path("path").textValue());
                    }
                    case "grant-trade-receipt" -> {
                        if (!trade) throw new IllegalArgumentException("未启用隔离签收验收");
                        mockAuth.grantTradeReceiptFixture();
                        yield Map.of("granted", true);
                    }
                    case "revoke-trade-receipt" -> {
                        if (!trade) throw new IllegalArgumentException("未启用隔离签收验收");
                        mockAuth.rehearsalRepository().mutateUsers(java.util.List.of(2L), "TEST_RECEIVER_REVOKED", false,
                                tx -> tx.update("UPDATE auth_user_role SET active=0 WHERE user_id=2 AND role_id=61"));
                        yield Map.of("revoked", true);
                    }
                    case "restore-trade-receipt" -> {
                        if (!nativeRpc) throw new IllegalArgumentException("未启用跨进程验收");
                        mockAuth.rehearsalRepository().mutateUsers(java.util.List.of(2L), "TEST_RECEIVER_REENABLED", false,
                                tx -> tx.update("UPDATE auth_user_role SET active=1 WHERE user_id=2 AND role_id=61"));
                        yield Map.of("granted", true);
                    }
                    case "revoke" -> {
                        mockAuth.rehearsalRepository().mutateUsers(java.util.List.of(3L), "TEST_REVOKED", false,
                                tx -> tx.update("UPDATE auth_user_role SET active=0 WHERE user_id=3"));
                        yield Map.of("revoked", true);
                    }
                    default -> throw new IllegalArgumentException("unknown rehearsal operation");
                };
            } catch (AuthzException rejected) {
                result = Map.of("error", rejected.code().name());
            }
            wire.println(json.writeValueAsString(result));
        }
    }

    private static LoopbackRpc openRpc(MarketingHandoffIdentityQueryTest fixture, String callerKey) throws Exception {
        // 测试提供方仅在 IPv6 环回导出，不采用工作站地址、注册中心或运行服务路由。
        if (NetworkInterface.networkInterfaces().anyMatch(it -> !"lo".equals(it.getName()))) {
            throw new IllegalStateException("身份核验演习只在单独的环回网络中运行");
        }
        var loopback = InetAddress.getByName("::1");
        for (String name : java.util.List.of("DUBBO_IP_TO_BIND", "DUBBO_IP_TO_REGISTRY")) {
            if (!"::1".equals(System.getenv(name))) throw new IllegalStateException("仅允许环回验收");
        }
        int port;
        try (var socket = new ServerSocket(0, 1, loopback)) {
            port = socket.getLocalPort();
        }
        var caller = new AuthAuthorizationProperties.TrustedCaller();
        caller.setService("marketing-content-service");
        caller.setPublicKey(callerKey);
        caller.setAudiences(Set.of("marketing-content-service"));
        caller.setOperations(Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY.name()));
        caller.setPermissionCodes(Set.of(MarketingHandoffOperations.ASSIGN, MarketingHandoffOperations.VERIFY_DUTY));
        var properties = new AuthAuthorizationProperties();
        var issuer = fixture.rehearsalIssuer();
        var pem = Files.createTempFile("isolated-handoff-auth-", ".pem");
        try {
            Files.writeString(pem, "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getEncoder().encodeToString(issuer.getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n");
            properties.setPrivateKeyFile(pem.toString());
            properties.setResponseKeyId("test-handoff-signer");
            properties.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
            properties.setTrustedCallers(Map.of("marketing-rehearsal", caller));
            var app = new ApplicationConfig("auth-handoff-loopback-fixture");
            app.setQosEnable(false);
            app.setEnableFileCache(false);
            var service = new ServiceConfig<MarketingHandoffIdentityRpc>();
            service.setApplication(app);
            service.setRegistry(new RegistryConfig("N/A"));
            service.setRegister(false);
            service.setScope("remote");
            service.setProtocol(new ProtocolConfig("dubbo", port));
            service.setInterface(MarketingHandoffIdentityRpc.class);
            service.setGroup(MarketingHandoffIdentityRpcConfiguration.GROUP);
            service.setVersion(MarketingHandoffIdentityRpcConfiguration.VERSION);
            service.setSerialization("fastjson2ctor");
            service.setPreferSerialization("fastjson2ctor");
            service.setRef(MarketingHandoffIdentityRpcConfiguration.provider(fixture.rehearsalRepository(), properties));
            try {
                service.export();
                var url = service.getExportedUrls().stream().filter(u -> "dubbo".equals(u.getProtocol())).findFirst().orElseThrow();
                if (!loopback.equals(InetAddress.getByName(url.getHost()))
                        || !loopback.equals(InetAddress.getByName(url.getParameter("bind.ip")))
                        || url.getPort() != port) throw new IllegalStateException("演习服务必须只监听环回");
                return new LoopbackRpc(service, port);
            } catch (RuntimeException failure) {
                service.unexport();
                throw failure;
            }
        } finally {
            Files.deleteIfExists(pem);
        }
    }

    private record LoopbackRpc(ServiceConfig<MarketingHandoffIdentityRpc> service, int port) implements AutoCloseable {
        @Override public void close() { service.unexport(); }
    }
}
