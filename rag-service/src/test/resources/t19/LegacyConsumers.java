package com.bkanent.memory.service;

import com.bkanent.agent.config.AgentChatProperties;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.milvus.listing.ListingMilvusService;
import com.bkanent.agent.milvus.memory.AgentMemoryMilvusService;
import com.bkanent.agent.model.rag.ListingRagQueryRequest;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.tool.AgentMilvusTool;
import com.bkanent.common.memory.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.rag.*;
import com.bkanent.listing.rpc.RagListingDomainRpcServiceImpl;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.memory.rpc.RagCandidateAuthorizationRpcServiceImpl;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import t19.Wire;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅用冻结版的服务类、公共契约与测试依赖编译。外部对象只经 Wire 交换。 */
public final class LegacyConsumers {
    // 旧端按冻结配置登记，不能从待测端读取期望值，否则无法发现评分版本漂移。
    static final String SCORING = "siliconflow-bge-reranker-v2-m3-relevance-v1";
    private final Map<String, String> config;
    private final ListingRagProperties properties = new ListingRagProperties();
    private final boolean versioned;
    private final boolean enhanced;
    private final MemoryRagTestSupport memory = new MemoryRagTestSupport();
    private final MemoryArchiveStore archive = new MemoryArchiveStore(memory.jdbc,
            JsonMapper.builder().addModule(new JavaTimeModule()).build());
    private final MemorySourceAuthorizer messages = mock(MemorySourceAuthorizer.class);
    private final AtomicInteger permits = new AtomicInteger();
    private boolean permissionUnavailable;
    private final RagCredentialContext token;

    public LegacyConsumers(Map<String, String> config) {
        this.config = config;
        versioned = Boolean.parseBoolean(config.get("versioned"));
        enhanced = Boolean.parseBoolean(config.get("enhanced"));
        token = new RagCredentialContext(config.get("token"));
        memory.properties.setSigningSecret(config.get("memory-service"));
        memory.properties.setAuthSigningSecret(config.get("auth"));
        memory.properties.setCandidateAuthorizationKeyId("contract-callback");
        memory.properties.setCandidateAuthorizationSecret(config.get("callback"));
        memory.properties.setVersionedAuthorizationRequired(versioned);
        memory.properties.setDomainSearchEnabled(true);
        memory.properties.setDomainProjectionEnabled(true);
        memory.properties.setSemanticScoringVersions(Set.of(SCORING));
    }

    public BiFunction<String, byte[][], byte[][]> callback() {
        var wire = new Wire();
        var permissions = new MemoryRagCandidateAuthorizationService(memory.jdbc, memory.projection, archive,
                mock(MemorySharingStore.class), messages);
        var provider = new RagCandidateAuthorizationRpcServiceImpl(memory.security, permissions);
        wire.bind(RagCandidateAuthorizationRpcService.class, (check, signature, scope) -> {
            assertEquals("42", scope.ownerId());
            assertEquals("marketing-agent", scope.agentId());
            assertEquals("conversation-t19", scope.conversationId());
            assertEquals(2, check.candidates().size());
            int pass = permits.incrementAndGet();
            if (permissionUnavailable) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            var response = provider.authorize(check, signature, scope);
            assertEquals(pass == 1 ? 1 : 0, response.authorizedDocumentIds().size());
            return response;
        });
        return wire;
    }

    public void exercise(BiFunction<String, byte[][], byte[][]> server) throws Exception {
        assertArtifact(ListingMilvusService.class, "agent-service");
        assertArtifact(ListingRagFacade.class, "listing-master-service");
        assertArtifact(MemoryRagSearchFacade.class, "memory-service");
        var auth = Wire.client(RagPrincipalRpcService.class, server);
        var retrieval = Wire.client(RagRetrievalRpcService.class, server);
        var index = Wire.client(RagIndexRpcService.class, server);
        var identity = listingIdentity(auth);
        listing(identity, retrieval);
        memory(auth, retrieval, Wire.client(MemoryRagRetrievalRpcService.class, server), index);
        management(identity, Wire.client(RagSpaceAdminRpcService.class, server), index);
        if (enhanced) new LegacyMatrix(identity, properties, token, retrieval, config).exercise();
    }

    private static void assertArtifact(Class<?> type, String module) {
        assertTrue(type.getProtectionDomain().getCodeSource().getLocation().getPath()
                .endsWith("/" + module + "/target/BOOT-INF/classes/"), module);
    }

    private ListingRagIdentity listingIdentity(RagPrincipalRpcService auth) {
        properties.setSecret(config.get("listing-master-service"));
        properties.setAuthResponseKeyId("auth-response");
        properties.setAuthResponseSecret(config.get("auth"));
        properties.setReadRoleCodes(Set.of("BROKER"));
        properties.setVersionedAuthorizationRequired(versioned);
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setCallerService("agent-service");
        caller.setSecret(config.get("agent-service"));
        properties.setTrustedCallers(Map.of("agent-current", caller));
        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("auth", auth);
        return new ListingRagIdentity(properties, factory.getBeanProvider(RagPrincipalRpcService.class));
    }

    private void listing(ListingRagIdentity identity, RagRetrievalRpcService endpoint) throws Exception {
        var calls = new ArrayList<RagSearchRequest>();
        RagRetrievalRpcService retrieval = (req, signature, credentials, scope) -> {
            assertEquals(versioned, scope.versionedAuthorization());
            assertEquals(versioned, credentials == null);
            calls.add(req);
            var result = endpoint.search(req, signature, credentials, scope);
            assertEquals(req.requestId(), result.requestId());
            assertEquals(enhanced ? "listing-gap-v1" : "rrf-v1", result.strategyVersion());
            if (enhanced) LegacyMatrix.checkResponse(req, result, true);
            assertEquals(req.candidateLimit(), result.candidates().size());
            return result;
        };
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("retrieval", retrieval);
        var listings = mock(ListingMapper.class);
        var outbox = mock(ListingRagOutbox.class);
        when(outbox.revisions(anyCollection())).thenAnswer(invocation -> {
            var revisions = new HashMap<Long, ListingRagOutbox.Revision>();
            for (Long id : invocation.<Collection<Long>>getArgument(0)) {
                revisions.put(id, new ListingRagOutbox.Revision(1, false, "synthetic", "event"));
            }
            return revisions;
        });
        var firstIds = new ArrayList<Long>();
        when(listings.selectProspectReadback(anyCollection())).thenAnswer(invocation -> {
            var ids = new ArrayList<>(invocation.<Collection<Long>>getArgument(0));
            if (firstIds.isEmpty()) firstIds.addAll(ids);
            else assertTrue(ids.containsAll(firstIds));
            var rows = new ArrayList<ListingEntity>();
            for (long id : ids) {
                var row = new ListingEntity();
                row.setId(id);
                row.setDeleted(0);
                row.setAddress("合成路");
                row.setTitle("回查房源" + id);
                // 首次仅留一套，第二次它也已下架，必须重查合并后的全部候选。
                boolean visible = calls.size() == 1 ? firstIds.get(0) == id : !firstIds.contains(id);
                row.setStatus(visible ? "ON_SALE" : "SOLD");
                rows.add(row);
            }
            return rows;
        });
        var facade = new ListingRagFacade(identity, new ListingRagGrantService(null, identity, outbox, properties),
                beans.getBeanProvider(RagRetrievalRpcService.class), listings, new ListingConverter(),
                new ListingKnowledgeDocumentAssembler(), outbox);
        var domain = new Wire();
        domain.bind(RagListingDomainRpcService.class, new RagListingDomainRpcServiceImpl(identity, facade, null, null));
        beans.registerSingleton("domain", Wire.client(RagListingDomainRpcService.class, domain));
        var auth = mock(AuthPermissionRpcService.class);
        when(auth.resolvePrincipal(token.accessToken())).thenReturn(new AuthenticatedPrincipal(42L));
        beans.registerSingleton("auth", auth);
        var settings = new AgentRagConsumerProperties();
        settings.setKeyId("agent-current");
        settings.setSigningSecret(config.get("agent-service"));
        var credentials = new AgentRagCredentialLeaseStore(settings, beans.getBeanProvider(AuthPermissionRpcService.class));
        var signing = new com.bkanent.agent.security.AgentRagRequestAuthentication(settings);
        var agent = new ListingMilvusService(beans.getBeanProvider(RagListingDomainRpcService.class),
                settings, credentials, signing);
        var knowledge = new AgentMemoryMilvusService(beans.getBeanProvider(RagRetrievalRpcService.class),
                beans.getBeanProvider(MemoryRagRpcService.class), beans.getBeanProvider(RagSpaceAdminRpcService.class),
                credentials, signing);
        try (var ignored = credentials.openAuthorization("Bearer " + token.accessToken())) {
            assertTrue(new AgentMilvusTool(knowledge, new AgentChatProperties()).searchKnowledge("合成问题")
                    .contains("KNOWLEDGE_SEARCH_DISABLED"));
            assertTrue(calls.isEmpty());
            var response = agent.query(new ListingRagQueryRequest("42", config.get("query"), 2, 20, 20,
                    null, null, null, null, null, null, null));
            assertEquals(List.of(2, 4), calls.stream().map(RagSearchRequest::candidateLimit).toList());
            assertNotEquals(calls.get(0).requestId(), calls.get(1).requestId());
            assertEquals(List.of(20, 200), calls.stream().map(r -> r.recall().keywordCandidates()).toList());
            assertEquals(List.of(20, 200), calls.stream().map(r -> r.recall().vectorCandidates()).toList());
            assertEquals(2, response.matches().size());
            assertEquals(2, response.retrieval().candidates().size());
            assertTrue(response.retrieval().stageStats().isEmpty());
            assertTrue(response.retrieval().failedStages().isEmpty());
            assertEquals(response.matches().stream().map(m -> m.listingId().toString()).toList(),
                    response.retrieval().candidates().stream().map(RagCandidate::sourceId).toList());
            assertEquals(response.matches().stream().map(m -> m.content()).toList(),
                    response.retrieval().candidates().stream().map(RagCandidate::content).toList());
            for (var candidate : response.retrieval().candidates()) {
                assertFalse(firstIds.contains(Long.valueOf(candidate.sourceId())));
                assertTrue(candidate.content().contains("回查房源"));
                assertTrue(candidate.metadata().isEmpty());
                assertEquals(SCORING, candidate.scoringVersion());
            }
            assertTrue(response.assembledContext().contains("回查房源"));
            for (long id : firstIds) assertFalse(response.assembledContext().contains("回查房源" + id));
            verify(listings, times(2)).selectProspectReadback(anyCollection());
        }
    }

    private void memory(RagPrincipalRpcService auth, RagRetrievalRpcService retrieval,
                        MemoryRagRetrievalRpcService domain, RagIndexRpcService index) throws Exception {
        var security = new MemoryRagSecurity(memory.properties, auth);
        var principal = security.authenticate(token);
        var record = MemoryRagTestSupport.preference("traffic", ".9", LocalDateTime.now(ZoneOffset.UTC));
        memory.upsert(record);
        var event = memory.latest(RagDocumentIds.preference("42", "traffic"));
        var signature = security.serviceAuthentication(RagOperation.SUBMIT, event.requestId(), event);
        var accepted = index.submit(event, signature);
        assertEquals(RagIndexState.ACCEPTED, accepted.state());
        assertEquals(accepted.eventId(), index.submit(event, signature).eventId());
        var status = new RagStatusRequest(1, "status", event.spaceId(), event.eventId(), null);
        assertEquals(event.contentHash(), index.getStatus(status,
                security.serviceAuthentication(RagOperation.GET_STATUS, status.requestId(), status)).contentHash());
        MemoryRagRetrievalRpcService observed = (req, signed, scope) -> {
            if (permissionUnavailable) {
                var failure = assertThrows(RagException.class, () -> domain.search(req, signed, scope));
                assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, failure.code());
                throw failure;
            }
            var response = domain.search(req, signed, scope);
            assertEquals("rrf-v1", response.strategyVersion());
            assertEquals(req.requestId(), response.requestId());
            return response;
        };
        var search = new MemoryRagSearchFacade(retrieval, security, memory.jdbc, memory.properties, memory.projection, observed);
        var request = RagSearchRequest.defaults("preference", "memory.preference", "交通");
        var threshold = new MemoryRagSearchRequest(request, 1, .8, null);
        var result = search.search(threshold, principal, token);
        assertEquals(1, result.matches().size());
        assertEquals("rrf-v1", result.retrieval().strategyVersion());
        assertEquals(.72, result.matches().get(0).domainScore(), 1e-12);
        assertEquals(SCORING, result.matches().get(0).candidate().scoringVersion());
        var rejected = search.search(new MemoryRagSearchRequest(request, 1, .81, null), principal, token);
        assertTrue(rejected.matches().isEmpty());
        assertTrue(rejected.retrieval().candidates().isEmpty());
        memory.properties.setSemanticScoringVersions(Set.of("unregistered"));
        assertEquals(RagErrorCode.SCORING_PROFILE_MISMATCH, assertThrows(RagException.class,
                () -> search.search(threshold, principal, token)).code());
        memory.properties.setSemanticScoringVersions(Set.of(SCORING));
        var context = new MemoryContextKey("42", "marketing", "marketing-agent", "conversation-t19");
        var history = prepareHistory(context);
        assertEquals(RagIndexState.ACCEPTED, index.submit(history,
                security.serviceAuthentication(RagOperation.SUBMIT, history.requestId(), history)).state());
        var privateResult = search.searchDomainCandidates(context, MemoryRagRecordType.PREFERENCE_HISTORY,
                "交通", 10, null, List.of(), "history");
        assertEquals(1, permits.get());
        assertEquals(List.of(history.documentId()), privateResult.stream().map(RagCandidate::documentId).toList());
        // 只撤回真源，故意让检索侧保留旧投影。第二次回调必须拦住仍可召回的片段。
        assertEquals(1, memory.jdbc.update("UPDATE memory_preference_block SET state='WITHDRAWN' WHERE block_id=?",
                history.document().sourceId()));
        assertTrue(search.searchDomainCandidates(context, MemoryRagRecordType.PREFERENCE_HISTORY,
                "交通", 10, null, List.of(), "revoked").isEmpty());
        assertEquals(2, permits.get());
        verify(messages, times(1)).requireCurrentMetadata(eq(context), anyList());
        if (enhanced) {
            // 恢复有效真源，再让许可服务不可用。必须返回原错误，不能沿用第一次的许可或返回空成功。
            assertEquals(1, memory.jdbc.update("UPDATE memory_preference_block SET state='ACTIVE' WHERE block_id=?",
                    history.document().sourceId()));
            permissionUnavailable = true;
            assertEquals(MemoryErrorCode.MEMORY_UNAVAILABLE, assertThrows(MemoryException.class,
                    () -> search.searchDomainCandidates(context, MemoryRagRecordType.PREFERENCE_HISTORY,
                            "交通", 10, null, List.of(), "unavailable")).code());
            assertEquals(3, permits.get());
        }
    }

    private RagIndexEvent prepareHistory(MemoryContextKey context) throws Exception {
        var sql = new ClassPathResource("20261020_memory_preference_history.sql")
                .getContentAsString(StandardCharsets.UTF_8).replace("USE bk_memory;", "")
                .replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        try (var connection = memory.jdbc.getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
        }
        var scope = MemoryScope.privateScope(context.domainId(), context.agentId());
        var key = new PreferenceBlockKey(context.ownerId(), context.ownerId(), scope, "traffic");
        String id = "p-" + key.identityHash();
        var version = new MemoryRevision(1, "a".repeat(64), "memory-v2.1");
        var source = new MemorySourceRef(MemorySourceRef.Kind.MESSAGE, context, "message", "event", 1L,
                new MemoryRevision(1, "d".repeat(64), "memory-v2.1"));
        var link = new MemorySourceDependency(source, null);
        var now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var value = MemoryJsonValue.string("通勤偏好");
        var transition = new PreferenceTransition("observation", 1, 1, PreferenceTransition.Assessment.PREFERENCE,
                PreferenceTransition.Change.OBSERVATION, PreferenceTransition.Polarity.AFFIRMATIVE,
                value, null, null, now, now, now, null, List.of(), .8, "extract-v1", List.of(link));
        var current = new PreferenceCurrentState(PreferenceCurrentState.Status.EFFECTIVE, value,
                List.of("observation"), List.of(), List.of(), .8, .9, now, List.of(link));
        var block = new PreferenceBlock(id, key, version, MemoryState.ACTIVE, current,
                new PreferenceHistoryCursor(id, 1, 1, 0));
        var projection = new MemoryV2RagProjectionService(memory.projection, memory.properties, memory.jdbc);
        memory.tx.executeWithoutResult(status -> {
            memory.jdbc.update("""
                    INSERT INTO memory_preference_block(block_id,key_hash,owner_id,domain_id,agent_id,
                        subject_ref,dimension_id,revision,last_ordinal) VALUES (?,?,?,?,?,?,?,1,1)
                    """, id, key.identityHash(), context.ownerId(), context.domainId(), context.agentId(),
                    context.ownerId(), "traffic");
            memory.jdbc.update("INSERT INTO memory_preference_revision(block_id,revision,content_hash,snapshot_json) VALUES (?,1,?,?)",
                    id, version.contentHash(), archive.encode(block));
            memory.jdbc.update("""
                    INSERT INTO memory_preference_transition(block_id,transition_id,history_ordinal,introduced_revision,
                        source_context_id,source_event_id,candidate_hash,transition_hash,source_json)
                    VALUES (?,'observation',1,1,?,'event',?,?,?)
                    """, id, "1".repeat(64), "2".repeat(64), "3".repeat(64), archive.encode(link));
            projection.preference(block, List.of(transition));
        });
        String space = MemoryRagSpaceIds.spaceId(MemoryRagRecordType.PREFERENCE_HISTORY,
                context.domainId(), context.agentId());
        return memory.latest(memory.jdbc.queryForObject(
                "SELECT document_id FROM memory_rag_projection WHERE space_id=?", String.class, space));
    }

    private void management(ListingRagIdentity identity, RagSpaceAdminRpcService admin, RagIndexRpcService index) {
        var request = new RagInspectRequest(1, "inspect", "listing.knowledge");
        var hash = RagCanonicalHash.requestHash(request);
        var credential = new RagCredentialContext(config.get("admin"));
        var user = identity.sign("rag-service", RagOperation.INSPECT, request.requestId(), hash,
                RagActorMode.USER, "42", credential);
        var inspection = admin.inspect(request, user, credential);
        assertTrue(inspection.ready());
        assertEquals(1024, inspection.dimension());
        var writer = identity.sign("rag-service", RagOperation.INSPECT, request.requestId(), hash,
                RagActorMode.SERVICE, "listing-master-service", null);
        assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                () -> admin.inspect(request, writer, null)).code());
        if (enhanced) {
            var broker = identity.sign("rag-service", RagOperation.INSPECT, request.requestId(), hash,
                    RagActorMode.USER, "42", token);
            assertEquals(RagErrorCode.FORBIDDEN, assertThrows(RagException.class,
                    () -> admin.inspect(request, broker, token)).code());
        }
        var provision = new RagProvisionRequest(1, "provision", request.spaceId(), inspection.schemaVersion(), 1024);
        var provisionAuth = identity.sign("rag-service", RagOperation.PROVISION, provision.requestId(),
                RagCanonicalHash.requestHash(provision), RagActorMode.USER, "42", credential);
        assertTrue(admin.provision(provision, provisionAuth, credential).ready());

        var event = new RagIndexEvent(1, "delete", "t19-event", request.spaceId(), RagDocumentIds.listing(9001L),
                1, inspection.schemaVersion(), RagIndexOperation.DELETE,
                RagCanonicalHash.documentHash(RagIndexOperation.DELETE, null), null,
                Instant.now().truncatedTo(ChronoUnit.MICROS));
        var submit = identity.sign("rag-service", RagOperation.SUBMIT, event.requestId(),
                RagCanonicalHash.requestHash(event), RagActorMode.SERVICE, "listing-master-service", null);
        var accepted = index.submit(event, submit);
        assertTrue(accepted.tombstone());
        var replay = new RagReplayRequest(1, "replay", request.spaceId(), event.eventId(), null);
        var replayAuth = identity.sign("rag-service", RagOperation.REPLAY, replay.requestId(),
                RagCanonicalHash.requestHash(replay), RagActorMode.USER, "42", credential);
        var result = admin.replay(replay, replayAuth, credential);
        assertEquals(event.eventId(), result.eventId());
        assertEquals(RagIndexState.ACCEPTED, result.state());
        assertEquals(accepted.latestAcceptedRevision(), result.latestAcceptedRevision());
        assertTrue(result.tombstone());
    }
}
