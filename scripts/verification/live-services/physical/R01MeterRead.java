package com.bkanent.listing.rag;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 只在本机只读候选进程内接收短期凭据。固定关键词与旧探针一致，不接受业务参数、权限或候选。 */
@Component
@Profile("t05-live-candidate & distributed")
public final class R01MeterRead {
    private final ListingRagIdentity identity;
    private final ListingRagGrantService grants;
    private final ListingRagFacade listings;
    private final ObjectProvider<RagRetrievalRpcService> rag;

    public R01MeterRead(ListingRagIdentity identity, ListingRagGrantService grants,
                        ListingRagFacade listings, @org.springframework.beans.factory.annotation.Qualifier("ragRetrievalRpcService")
                        ObjectProvider<RagRetrievalRpcService> rag) {
        this.identity = identity;
        this.grants = grants;
        this.listings = listings;
        this.rag = rag;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void listen() throws Exception {
        var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of("read.sock"));
        var worker = new Thread(() -> {
            try (server) {
                for (int n = 0; n < 12; n++) {
                    try (var client = server.accept()) {
                        String result;
                        try {
                            byte[] packet = Channels.newInputStream(client).readNBytes(16500);
                            String value = new String(packet, StandardCharsets.US_ASCII);
                            String[] parts = value.split("\\n", -1);
                            if (parts.length > 2 || !parts[0].matches("[A-Za-z0-9._~+/=-]{16,16384}"))
                                throw new IllegalArgumentException();
                            UUID id = parts.length == 1 ? UUID.randomUUID() : UUID.fromString(parts[1]);
                            if (parts.length == 2 && !java.nio.file.Files.isRegularFile(
                                    java.nio.file.Path.of("/run/r01-meter", id + ".case")))
                                throw new IllegalArgumentException();
                            result = run(new RagCredentialContext(parts[0]), id);
                        } catch (Exception e) {
                            result = "FAIL " + e.getClass().getSimpleName()
                                    + (e instanceof RagException r ? " " + r.code() : "");
                        }
                        Channels.newOutputStream(client).write(result.getBytes(StandardCharsets.US_ASCII));
                    }
                }
            } catch (java.io.IOException closed) {
                // 不输出套接字输入或认证错误原文。
            }
        }, "r01-keyword-meter");
        worker.setDaemon(true);
        worker.start();
    }

    private String run(RagCredentialContext credentials, UUID id) throws Exception {
        var principal = identity.requireReader(credentials);
        var q = new RagSearchRequest(1, id.toString(), "listing.knowledge", "两室一厅", List.of(),
                new RagRecallOptions(false, RagRecallMode.KEYWORD, 100, null), null,
                false, null, 100, RagFailurePolicy.STRICT).normalized();
        if (principal.versionedAuthorization() || q.requestedMode() != RagSearchMode.KEYWORD) return "FAIL POLICY";
        var scope = grants.scope(principal, q);
        var auth = identity.sign("rag-service", RagOperation.SEARCH, q.requestId(), RagCanonicalHash.requestHash(q),
                RagActorMode.USER, principal.userId().toString(), credentials);
        var response = rag.getObject().search(q, auth, credentials, scope);
        if (!q.requestId().equals(response.requestId()) || !q.spaceId().equals(response.spaceId())
                || response.effectiveMode() != RagSearchMode.KEYWORD || response.degraded()
                || !response.failedStages().isEmpty() || response.candidates().isEmpty()
                || response.candidates().stream().anyMatch(v -> v.vectorScore() != null || v.rawRerankScore() != null))
            return "FAIL RESPONSE";
        var current = identity.requireReader(credentials);
        if (!principal.userId().equals(current.userId()) || current.versionedAuthorization()) return "FAIL IDENTITY";
        var search = new RagListingSearchRequest(1, q.requestId(), q.query(), null, null, null,
                null, null, null, 100, null, 100);
        // 调用同一版原回查方法；保持原入口的双路契约，计量时单列关键词诊断。
        var latest = ListingRagFacade.class.getDeclaredMethod("latest", List.class, AuthRagPrincipal.class,
                RagListingSearchRequest.class, Long.class);
        if (!latest.trySetAccessible()) return "FAIL ACCESS";
        var rows = (List<?>) latest.invoke(listings, response.candidates(), current, search, null);
        if (rows.isEmpty()) return "FAIL DOMAIN";
        return "OK " + q.requestId() + " " + response.candidates().size() + " " + rows.size();
    }
}
