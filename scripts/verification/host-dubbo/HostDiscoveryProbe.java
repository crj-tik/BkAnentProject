package com.bkanent.verification;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagIndexRpcService;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.apache.dubbo.rpc.RpcException;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 只订阅接口；不导出服务，只查专用账号及合成房源账本，不触发模型或写入。 */
public final class HostDiscoveryProbe {
    private static final PrintStream SUMMARY = System.out;
    private static final String CALLER = "listing-master-service";
    private static final String SPACE = "listing.knowledge";
    private static String stage = "bootstrap";

    public static void main(String[] args) {
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(new PrintStream(OutputStream.nullOutputStream()));
        int code = 1;
        try {
            run();
            code = 0;
        } catch (Throwable e) {
            // 远端异常可能包含参数；只打印限定类别和类名，不打印错误文本。
            for (int i = 0; i < 5 && e != null; i++, e = e.getCause()) {
                SUMMARY.println("FAIL stage=" + stage + " type=" + e.getClass().getSimpleName()
                        + (e instanceof RagException r ? " code=" + r.code() : "")
                        + (e instanceof RpcException r ? " rpcCode=" + r.getCode() : "")
                        + (e instanceof java.net.ConnectException && e.getMessage() != null ? " target="
                        + java.util.regex.Pattern.compile("[0-9.]+:[0-9]+").matcher(e.getMessage()).results()
                        .map(java.util.regex.MatchResult::group).findFirst().orElse("unknown") : ""));
            }
        }
        System.exit(code);
    }

    private static void run() {
        var app = new ApplicationConfig("r01-host-discovery-verification");
        app.setQosEnable(false);
        app.setRegisterConsumer(false);
        var registry = new RegistryConfig(env("PROBE_REGISTRY"));
        registry.setRegister(false);
        registry.setEnableEmptyProtection(false);
        registry.setUseAsConfigCenter(false);
        registry.setUseAsMetadataCenter(false);
        var auth = reference(RagPrincipalRpcService.class, null);
        var rag = reference(RagIndexRpcService.class, null);
        var absent = reference(RagIndexRpcService.class, "r01-no-provider");
        var boot = DubboBootstrap.getInstance().application(app).registry(registry)
                .reference(auth).reference(rag).reference(absent);
        try {
            boot.start();
            stage = "auth";
            var credentials = new RagCredentialContext(env("PROBE_TOKEN"));
            byte[] key = bytes("LISTING_RAG_RPC_SECRET");
            String id = UUID.randomUUID().toString();
            var request = signed(RagOperation.RESOLVE_PRINCIPAL, id, RagCanonicalHash.credentialDigest(credentials), credentials, key);
            var authRpc = auth.get();
            verifyDirectory(auth, "auth", 21881, 20881);
            var principal = authRpc.resolveRagPrincipal(credentials, request);
            RagRequestSigner.verify(principal.attestation(), RagCanonicalHash.principalHash(principal), CALLER,
                    RagOperation.RESOLVE_PRINCIPAL_RESPONSE, id, credentials, new RagSigningKey(env("AUTH_RAG_RPC_RESPONSE_KEY_ID"),
                            "auth-service", null, Set.of(RagOperation.RESOLVE_PRINCIPAL_RESPONSE), bytes("AUTH_RAG_RPC_RESPONSE_SECRET")), Instant.now());
            require("ADMIN".equals(principal.roleCode()) && principal.accountActive() && principal.roleActive()
                    && principal.expiresAtEpochSecond() > Instant.now().getEpochSecond()
                    && principal.attestation().actorMode() == RagActorMode.USER
                    && env("PROBE_ACTOR").equals(principal.userId().toString())
                    && env("PROBE_ACTOR").equals(principal.attestation().actorId()));
            SUMMARY.println("PASS auth.resolveRagPrincipal role=ADMIN responseSignature=VERIFIED");
            stage = "rag";
            var status = new RagStatusRequest(1, UUID.randomUUID().toString(), SPACE, null, "listing:539010000");
            String hash = RagCanonicalHash.requestHash(status);
            var signature = signed(RagOperation.GET_STATUS, status.requestId(), hash, null, key);
            var indexRpc = rag.get();
            verifyDirectory(rag, "rag", 21898, 20898);
            try {
                var result = indexRpc.getStatus(status, signature);
                require(status.documentId().equals(result.documentId()) && status.requestId().equals(result.requestId())
                        && SPACE.equals(result.spaceId()) && result.revision() > 0);
                SUMMARY.println("PASS rag.getStatus ledger=RETURNED");
            } catch (RagException r) {
                if (r.code() != RagErrorCode.NOT_FOUND || r.field() != null) throw r;
                SUMMARY.println("PASS rag.getStatus ledger=NOT_FOUND_AFTER_AUTHORIZATION");
            }
            stage = "wrong-signature";
            byte[] wrong = new byte[32];
            new SecureRandom().nextBytes(wrong);
            rejected(() -> auth.get().resolveRagPrincipal(credentials, signed(RagOperation.RESOLVE_PRINCIPAL,
                    UUID.randomUUID().toString(), RagCanonicalHash.credentialDigest(credentials), credentials, wrong)));
            rejected(() -> rag.get().getStatus(status, signed(RagOperation.GET_STATUS, status.requestId(), hash, null, wrong)));
            SUMMARY.println("PASS auth+rag wrongSignature=AUTHENTICATION_FAILED");
            stage = "empty-directory";
            try {
                absent.get().getStatus(status, signature);
                throw new IllegalStateException();
            } catch (RpcException e) {
                // 仅认目录无提供者，超时、解码及业务拒绝都不能证明没有静态地址回退。
                require(!absent.getInvoker().isAvailable() && e.getMessage().contains("No provider available"));
            }
            SUMMARY.println("PASS registeredInterfaceWithAbsentVersion=NO_PROVIDER (valid signature, active forwards)");
        } finally {
            boot.destroy();
        }
    }

    private static void verifyDirectory(ReferenceConfig<?> reference, String service, int published, int rpc) {
        var cluster = (org.apache.dubbo.rpc.cluster.ClusterInvoker<?>) reference.getInvoker();
        var directory = cluster.getDirectory();
        require(directory instanceof org.apache.dubbo.registry.integration.RegistryDirectory<?>);
        var invokers = directory.getAllInvokers();
        require(invokers.size() == 1);
        var target = invokers.get(0).getUrl();
        boolean host = "true".equals(System.getenv("BK_HOST_DUBBO_ENABLED"));
        require("dubbo".equals(target.getProtocol()) && target.getPort() == (host ? published : rpc)
                && host == "127.0.0.1".equals(target.getHost())
                && host == "bk-host-loopback".equals(target.getParameter("client")));
        SUMMARY.println(service + " directory=RegistryDirectory target=" + target.getAddress());
    }

    private static <T> ReferenceConfig<T> reference(Class<T> type, String version) {
        var reference = new ReferenceConfig<T>();
        reference.setInterface(type);
        if (version != null) reference.setVersion(version);
        reference.setProtocol("dubbo");
        reference.setParameters(Map.of("serialization", "fastjson2ctor"));
        reference.setCheck(false);
        reference.setInjvm(false);
        reference.setRetries(0);
        reference.setTimeout(5000);
        reference.setCluster("failfast");
        return reference;
    }

    private static RagAuthEnvelope signed(RagOperation op, String id, String hash, RagCredentialContext credential, byte[] key) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, "listing-current", credential == null ? "rag-service" : "auth-service",
                CALLER, op, id, hash, credential == null ? RagActorMode.SERVICE : RagActorMode.USER,
                credential == null ? CALLER : env("PROBE_ACTOR"), now, now + 60, RagCanonicalHash.credentialDigest(credential), null), key);
    }

    private static void rejected(Runnable attempt) {
        try { attempt.run(); } catch (RagException r) { if (r.code() == RagErrorCode.AUTHENTICATION_FAILED) return; throw r; }
        throw new IllegalStateException();
    }

    private static void require(boolean condition) { if (!condition) throw new IllegalStateException(); }
    private static String env(String key) { return java.util.Objects.requireNonNull(System.getenv(key)); }
    private static byte[] bytes(String key) { return env(key).getBytes(StandardCharsets.UTF_8); }
}
