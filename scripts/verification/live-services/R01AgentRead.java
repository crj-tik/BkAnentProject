package com.bkanent.agent.live;

import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.security.AgentRagRequestAuthentication;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingMasterRpcService;
import com.bkanent.common.rpc.MemoryRagRpcService;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** 工作台专用联调入口。仅监听私有目录内的本地套接字，使用 Agent 已装配的真实 RPC 引用。 */
@Component
@Profile("t05-r01-readonly & t05-live-candidate")
public class R01AgentRead {
    private final AgentRagCredentialLeaseStore leases;
    private final AgentRagRequestAuthentication signer;
    private final AgentPermissionService permissions;
    private final ListingMasterRpcService listings;
    private final MemoryRagRpcService memory;

    public R01AgentRead(AgentRagCredentialLeaseStore leases, AgentRagRequestAuthentication signer,
                        AgentPermissionService permissions, ListingMasterRpcService listings,
                        @Qualifier("memoryRagBridge") MemoryRagRpcService memory) {
        this.leases = leases;
        this.signer = signer;
        this.permissions = permissions;
        this.listings = listings;
        this.memory = memory;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void listen() throws Exception {
        var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of("read.sock"));
        var worker = new Thread(() -> {
            try (server) {
                while (server.isOpen()) {
                    try (var client = server.accept()) {
                        byte[] packet = Channels.newInputStream(client).readNBytes(16500);
                        String result = verify(new String(packet, StandardCharsets.US_ASCII));
                        Channels.newOutputStream(client).write(result.getBytes(StandardCharsets.US_ASCII));
                    }
                }
            } catch (Exception ignored) {
                // 通道中断即停止，不写凭据或异常原文。
            }
        }, "r01-business-read");
        worker.setDaemon(true);
        worker.start();
    }

    private String verify(String packet) {
        String phase = "AUTH";
        if (!packet.matches("[1-9][0-9]{0,18} [A-Za-z0-9._~+/=-]{16,16384}")) return "INVALID";
        String[] fields = packet.split(" ", 2);
        String user = fields[0];
        try (var lease = leases.openAuthorization("Bearer " + fields[1])) {
            var credentials = leases.credentials(user);
            if (!user.equals(String.valueOf(leases.verifiedIdentity(user).principal().userId()))) return "DENIED";
            phase = "PERMISSION";
            permissions.assertPermission(user, "agent.rag.listing.query", "listing rag query");
            permissions.assertPermission(user, "agent.rag.memory.search", "memory rag search");
            permissions.assertPermission(user, "memory.search", "memory search");
            phase = "LISTING";
            // 只读合成源首个编号。用户不可指定查询、房源编号、空间或召回策略。
            var read = new RagListingReadRequest(1, UUID.randomUUID().toString(), 539010000L, null);
            var rows = listings.read(read, signer.user(read, read.requestId(), "listing-master-service",
                    RagOperation.READ, user, credentials), credentials);
            if (rows.size() != 1 || !read.listingId().equals(rows.get(0).id())) return "LISTING_MISMATCH";
            phase = "MEMORY";
            var search = new RagSearchRequest(1, UUID.randomUUID().toString(), "memory.preference",
                    "r01-t05-private-check", List.of(), new RagRecallOptions(false, RagRecallMode.KEYWORD, 5, null),
                    null, false, null, 5, RagFailurePolicy.STRICT).normalized();
            if (search.requestedMode() != RagSearchMode.KEYWORD) return "INVALID_MODE";
            var request = new MemoryRagSearchRequest(search, 5, null, null);
            var result = memory.search(request, signer.user(request, search.requestId(), "memory-service",
                    RagOperation.SEARCH, user, credentials), credentials);
            var report = result.retrieval();
            if (!search.requestId().equals(report.requestId()) || !search.spaceId().equals(report.spaceId())
                    || report.requestedMode() != RagSearchMode.KEYWORD || report.effectiveMode() != RagSearchMode.KEYWORD
                    || report.degraded() || !report.failedStages().isEmpty()
                    || !report.candidates().isEmpty() || !result.matches().isEmpty()) return "MEMORY_MISMATCH";
            return "OK " + read.requestId() + " " + search.requestId();
        } catch (Exception failure) {
            return phase + "_" + (failure instanceof RagException rag ? rag.code().name()
                    : failure.getClass().getSimpleName());
        }
    }
}
