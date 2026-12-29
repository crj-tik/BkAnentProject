package com.bkanent.listing.rag;

import com.bkanent.common.rag.*;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.security.AgentRagRequestAuthentication;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.memory.config.MemoryRagProperties;
import com.bkanent.memory.service.MemoryRagSecurity;
import com.bkanent.common.rpc.RagIndexRpcService;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.Set;
import java.util.UUID;

/** 在已核定的 Listing 制品内只读联调。无提供方、注册、调度、索引提交或模型调用。 */
public final class R01ListingStatus {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ApplicationConfig APP = new ApplicationConfig("listing-master-service");
    private static final RegistryConfig DIRECT = new RegistryConfig("N/A");

    private static <T> ReferenceConfig<T> reference(Class<T> type, String address) {
        var rpc = new ReferenceConfig<T>();
        rpc.setApplication(APP);
        rpc.setRegistry(DIRECT);
        rpc.setInterface(type);
        String serialization = type == AuthPermissionRpcService.class ? "fastjson2" : "fastjson2ctor";
        rpc.setUrl("dubbo://" + address + "?serialization=" + serialization);
        rpc.setCheck(false);
        rpc.setInjvm(false);
        rpc.setRetries(0);
        rpc.setTimeout(5000);
        rpc.setCluster("failfast");
        return rpc;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException();
    }

    private static ListingEntity row(JsonNode r) {
        var entity = new ListingEntity();
        entity.setId(r.required("id").longValue());
        entity.setDeleted(r.required("deleted").intValue());
        entity.setTitle(r.required("title").asText());
        entity.setAddress(r.required("address").asText());
        entity.setLayout(r.required("layout").asText());
        entity.setArea(r.required("area").decimalValue());
        entity.setTotalPrice(r.required("totalPrice").decimalValue());
        entity.setStatus(r.required("status").asText());
        entity.setFloorLevel(r.required("floorLevel").asText(null));
        entity.setDecoration(r.required("decoration").asText(null));
        entity.setSchoolZone(r.required("schoolZone").asText(null));
        entity.setTraffic(r.required("traffic").asText(null));
        entity.setDescription(r.required("description").asText(null));
        entity.setVerificationStatus(r.required("verificationStatus").asText());
        entity.setOcrStatus(r.required("ocr").asText());
        return entity;
    }

    private static String verifyUser(JsonNode input, StaticListableBeanFactory beans, ListingRagIdentity identity,
                                     ListingRagProperties properties, ListingRagOutbox outbox) throws Exception {
        long actor = input.required("actor").longValue();
        var auth = reference(AuthPermissionRpcService.class, "auth-service:20881");
        var permissions = auth.get();
        beans.addBean("permissions", permissions);
        var agent = new AgentRagConsumerProperties();
        agent.setKeyId("agent-current");
        agent.setSigningSecret(input.required("agent").textValue());
        var leases = new AgentRagCredentialLeaseStore(agent, beans.getBeanProvider(AuthPermissionRpcService.class));
        var signer = new AgentRagRequestAuthentication(agent);
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setCallerService("agent-service");
        caller.setSecret(agent.getSigningSecret());
        properties.getTrustedCallers().put(agent.getKeyId(), caller);
        try (var lease = leases.openAuthorization("Bearer " + input.required("token").textValue())) {
            String user = Long.toString(actor);
            var credentials = leases.credentials(user);
            var principal = identity.requireReader(credentials);
            require(principal.userId() == actor);
            // 不借用管理员标志跳过操作级权限。验证后只签原始过滤，不进入需要外发正文的检索。
            if (!permissions.hasPermission(actor, "agent.rag.listing.query")) return "AGENT_DENIED";
            var grants = new ListingRagGrantService(null, identity, outbox, properties);
            var requests = input.required("requests");
            require(requests.size() == 20);
            for (var data : requests) {
                var q = JSON.treeToValue(data, RagSearchRequest.class);
                var request = new RagSearchRequest(1, UUID.randomUUID().toString(), q.spaceId(), q.query(), q.filters(),
                        q.recall(), q.fusion(), q.semanticRerank(), q.rerankCandidates(), q.candidateLimit(), q.failurePolicy());
                RagListingIdFilter.require(request);
                var envelope = signer.user(request, request.requestId(), ListingRagIdentity.SERVICE,
                        RagOperation.SEARCH, user, credentials);
                identity.verifyCaller(request, request.requestId(), RagOperation.SEARCH, envelope, credentials);
                require(user.equals(envelope.actorId()) && envelope.actorMode() == RagActorMode.USER);
                require(grants.scope(principal, request).requestHash().equals(RagCanonicalHash.requestHash(request)));
            }
            require(identity.requireReader(credentials).userId() == actor);
            // 只验证开发用户自己的读权限、签名和 Auth 回签，不触发私有正文检索或创建记忆。
            if (!permissions.hasPermission(actor, "memory.search")) return "MEMORY_DENIED";
            var memory = new MemoryRagProperties();
            memory.setSigningSecret(input.required("memory").textValue());
            memory.setAuthKeyId(properties.getAuthResponseKeyId());
            memory.setAuthSigningSecret(properties.getAuthResponseSecret());
            var trusted = new MemoryRagProperties.TrustedCaller();
            trusted.setCallerService("agent-service");
            trusted.setSecret(agent.getSigningSecret());
            memory.getTrustedCallers().put(agent.getKeyId(), trusted);
            var security = new MemoryRagSecurity(memory, beans.getBean(RagPrincipalRpcService.class));
            var read = RagSearchRequest.defaults(UUID.randomUUID().toString(), "memory.preference", "preference history");
            var business = new MemoryRagSearchRequest(read, 5, null, null);
            var proof = signer.user(business, read.requestId(), "memory-service", RagOperation.SEARCH, user, credentials);
            require(security.verifyCaller(business, read.requestId(), proof, credentials).userId() == actor);
            return "READER";
        } finally {
            auth.destroy();
        }
    }

    public static void main(String[] args) {
        var summary = System.out;
        var muted = new PrintStream(OutputStream.nullOutputStream());
        System.setOut(muted);
        System.setErr(muted);
        String phase = "INPUT";
        int checked = 0;
        try {
            var input = JSON.readTree(System.in);
            var properties = new ListingRagProperties();
            properties.setSecret(input.required("signing").textValue());
            properties.setAuthResponseKeyId(input.required("responseKeyId").textValue());
            properties.setAuthResponseSecret(input.required("response").textValue());
            properties.setReadRoleCodes(Set.of("ADMIN", "BROKER"));
            var source = new ListingProjectionSource("source.json");
            var outbox = new ListingRagOutbox(null, null, JSON, new ListingConverter(),
                    new ListingKnowledgeDocumentAssembler(), properties);
            outbox.useSource(source);
            APP.setQosEnable(false);
            APP.setRegisterConsumer(false);
            phase = "REFERENCE";
            var statusRef = reference(RagIndexRpcService.class, "rag-service:20898");
            var authRef = reference(RagPrincipalRpcService.class, "auth-service:20881");
            var beans = new StaticListableBeanFactory();
            if (input.hasNonNull("token")) beans.addBean("principal", authRef.get());
            var identity = new ListingRagIdentity(properties, beans.getBeanProvider(RagPrincipalRpcService.class));
            var index = statusRef.get();
            var rows = input.required("rows");
            require(rows.size() == 120);
            int active = 0;
            for (var record : rows) {
                phase = "READBACK";
                var entity = row(record);
                var revision = new ListingRagOutbox.Revision(record.required("rev").asLong(),
                        record.required("gone").asInt() == 1, record.required("hash").asText(),
                        record.required("event").asText());
                if (revision.tombstone()) {
                    require(entity.getDeleted() == 1 && source.restore(entity.getId(), revision.revision(), null) == null);
                } else {
                    require(outbox.verifiedSource(entity.getId(), revision, entity).isPresent());
                    active++;
                }
                // 与 Listing 调度器使用相同的签名和只读状态 RPC，任何缺件均停止，不补交或重放。
                phase = "GET_STATUS";
                var request = new RagStatusRequest(1, UUID.randomUUID().toString(), ListingRagIdentity.SPACE,
                        revision.eventId(), null);
                var status = index.getStatus(request, identity.sign("rag-service", RagOperation.GET_STATUS,
                        request.requestId(), RagCanonicalHash.requestHash(request), RagActorMode.SERVICE,
                        ListingRagIdentity.SERVICE, null));
                phase = "WATERMARK";
                require(status != null && status.contractVersion() == 1 && request.requestId().equals(status.requestId())
                        && request.eventId().equals(status.eventId()) && request.spaceId().equals(status.spaceId())
                        && RagDocumentIds.listing(entity.getId()).equals(status.documentId())
                        && status.latestAcceptedRevision() == revision.revision() && status.revision() == revision.revision()
                        && status.tombstone() == revision.tombstone() && revision.hash().equals(status.contentHash())
                        && status.state().name().equals(record.required("state").asText())
                        && status.keyword().appliedRevision() == record.required("keyword").asLong()
                        && status.vector().appliedRevision() == record.required("vector").asLong());
                checked++;
            }
            require(active == 110);
            String user = "MISSING";
            if (input.hasNonNull("token")) {
                phase = "AUTH";
                user = verifyUser(input, beans, identity, properties, outbox);
            }
            summary.printf("R01_STATUS OK %d %d %s%n", checked, active, user);
            statusRef.destroy();
            authRef.destroy();
        } catch (Throwable failure) {
            summary.printf("R01_STATUS FAILED %s %d %s%n", phase, checked, failure.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
