package com.bkanent.memory.service;

import com.bkanent.common.memory.*;
import com.bkanent.memory.config.MemoryV2SecurityProperties;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.bkanent.memory.service.MemoryArchiveStore.*;

/** Checks authoritative source versions and grants, including transitive shared dependencies. */
@Component
public class MemorySourceAuthorizer {
    private final MemoryArchiveStore store;
    private final MemorySharingStore sharing;
    private final MemoryAccessPolicy policy;
    private final MemoryV2SecurityProperties callers;
    @org.springframework.beans.factory.annotation.Autowired
    private CustomerMemorySourceVerifier customerHistory;

    public MemorySourceAuthorizer(MemoryArchiveStore store, MemorySharingStore sharing, MemoryAccessPolicy policy) {
        this(store, sharing, policy, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MemorySourceAuthorizer(MemoryArchiveStore store, MemorySharingStore sharing, MemoryAccessPolicy policy,
                                  MemoryV2SecurityProperties callers) {
        this.store = store;
        this.sharing = sharing;
        this.policy = policy;
        this.callers = callers;
    }

    void requireCurrent(MemoryContextKey recipient, List<MemorySourceDependency> dependencies) {requireCurrent(recipient,dependencies,null);}
    void requireCurrent(MemoryContextKey recipient,List<MemorySourceDependency> dependencies,MemoryRequestProof proof){
        int[] budget = {500};
        var verified = new HashSet<String>();
        for (var dependency : dependencies) check(recipient, dependency, new HashSet<>(), 0, budget, false, verified,proof);
    }

    void requireCurrentMetadata(MemoryContextKey recipient, List<MemorySourceDependency> dependencies) {
        int[] budget = {500};
        var verified = new HashSet<String>();
        for (var dependency : dependencies) check(recipient, dependency, new HashSet<>(), 0, budget, true, verified,null);
    }

    private void check(MemoryContextKey recipient, MemorySourceDependency dependency, Set<String> visiting,
                       int depth, int[] budget, boolean metadata, Set<String> verified,MemoryRequestProof proof) {
        var source = dependency.source();
        String identity = MemoryCanonicalHash.contentHash(List.of(recipient, dependency));
        if (verified.contains(identity)) return;
        require(depth < 8 && --budget[0] >= 0, MemoryErrorCode.FORBIDDEN);
        require(visiting.add(identity), MemoryErrorCode.FORBIDDEN);
        try {
            if(CustomerHistoryExport.customerSource(source)){
                require(dependency.grant()==null&&recipient.equals(source.contextKey())&&customerHistory!=null&&proof!=null,MemoryErrorCode.FORBIDDEN);
                customerHistory.require(source,proof);
            } else if (source.kind() == MemorySourceRef.Kind.MESSAGE) {
                require(dependency.grant() == null && recipient.equals(source.contextKey()) && source.sourceEventId() != null, MemoryErrorCode.FORBIDDEN);
                String columns = metadata ? "sequence_no,content_hash,content_revision,schema_version,source_event_id,state" : "*";
                var row = store.one("SELECT " + columns + " FROM memory_message WHERE context_id=? AND message_id=? FOR UPDATE",
                        key(source.contextKey()), source.sourceId());
                require(row != null, MemoryErrorCode.ARCHIVE_NOT_CONFIRMED);
                String state = (String) row.get("state");
                require("ACTIVE".equals(state), "DELETION_PENDING".equals(state) || "DELETED".equals(state)
                        ? MemoryErrorCode.DELETED : MemoryErrorCode.WITHDRAWN);
                require(source.version().contentHash().equals(row.get("content_hash"))
                        && source.version().revision() == number(row, "content_revision")
                        && source.version().schemaVersion().equals(row.get("schema_version"))
                        && source.sourceEventId().equals(row.get("source_event_id"))
                        && source.sourceSequence() == number(row, "sequence_no"), MemoryErrorCode.VERSION_CONFLICT);
                if (metadata) {
                    var nestedSources = store.jdbc.query("SELECT dependency_json FROM memory_source_dependency WHERE target_context_id=? "
                                    + "AND target_kind='MESSAGE' AND target_id=? AND target_revision=? LIMIT 501",
                            (rs, n) -> store.decode(rs.getString(1), MemorySourceDependency.class), key(recipient), source.sourceId(), source.version().revision());
                    for (var nested : nestedSources) check(recipient, nested, visiting, depth + 1, budget, true, verified,proof);
                } else {
                    MemoryMessage message = store.decode((String) row.get("payload_json"), MemoryMessage.class);
                    require(source.equals(message.source()) && MemoryCanonicalHash.messageHash(message).equals(row.get("content_hash")),
                            MemoryErrorCode.MEMORY_UNAVAILABLE);
                    for (var response : message.toolResponses()) {
                        for (var nested : response.dependencies()) check(recipient, nested, visiting, depth + 1, budget, false, verified,proof);
                    }
                    for (var nested : message.dependencies()) check(recipient, nested, visiting, depth + 1, budget, false, verified,proof);
                }
            } else if (source.kind() == MemorySourceRef.Kind.SHARED_EXPORT) {
                require(dependency.grant() != null && recipient.ownerId().equals(source.contextKey().ownerId()), MemoryErrorCode.FORBIDDEN);
                var ref = new MemoryExportRef(source.sourceId(), source.contextKey(), source.version());
                var grant = sharing.findCurrentGrantForUpdate(dependency.grant().grantId())
                        .orElseThrow(() -> new MemoryException(MemoryErrorCode.FORBIDDEN));
                var header = sharing.findHeader(ref, true).orElseThrow(() -> new MemoryException(MemoryErrorCode.NOT_FOUND));
                require(dependency.grant().equals(grant.grant()), MemoryErrorCode.FORBIDDEN);
                var request = new MemoryGrantRequest(new MemoryRequestEnvelope(MemoryV2Contract.OPERATION_GET_GRANT,
                        "memory-source-check", MemoryV2Contract.MEMORY_AUDIENCE, "source-check", "0".repeat(64), 2),
                        recipient, ref, grant.scope(), grant.matterId(), grant.purpose());
                policy.requireShared(Long.parseLong(recipient.ownerId()), request, header, grant, Instant.now());
                var export = sharing.readPayload(ref);
                policy.requirePayload(request, header, grant, export);
                for (var nested : export.dependencies()) check(source.contextKey(), nested, visiting, depth + 1, budget, metadata, verified,proof);
            } else if (source.kind() == MemorySourceRef.Kind.OUTCOME || source.kind() == MemorySourceRef.Kind.DOMAIN_RECORD) {
                require(dependency.grant() == null && source.sourceEventId() != null, MemoryErrorCode.FORBIDDEN);
                var row = store.one("SELECT owner_id,domain_id,agent_id,source_caller,source_kind,source_id,source_event_id,"
                                + "source_revision,source_hash,source_schema_version,source_state FROM memory_experience_event "
                                + "WHERE source_context_id=? AND source_event_id=? FOR UPDATE",
                        key(source.contextKey()), source.sourceEventId());
                require(row != null, MemoryErrorCode.ARCHIVE_NOT_CONFIRMED);
                require("ACTIVE".equals(row.get("source_state")), "DELETED".equals(row.get("source_state"))
                        ? MemoryErrorCode.DELETED : MemoryErrorCode.WITHDRAWN);
                require(source.contextKey().ownerId().equals(row.get("owner_id"))
                        && source.contextKey().domainId().equals(row.get("domain_id"))
                        && source.contextKey().agentId().equals(row.get("agent_id"))
                        && source.kind().name().equals(row.get("source_kind"))
                        && source.sourceId().equals(row.get("source_id"))
                        && source.sourceEventId().equals(row.get("source_event_id"))
                        && source.version().revision() == number(row, "source_revision")
                        && source.version().contentHash().equals(row.get("source_hash"))
                        && source.version().schemaVersion().equals(row.get("source_schema_version")), MemoryErrorCode.VERSION_CONFLICT);
                if (callers != null) {
                    var caller = callers.getTrustedCallers().get(row.get("source_caller"));
                    require(caller != null && caller.isExperienceOutcomePublisher()
                                    && caller.allows(source.contextKey().domainId(), source.contextKey().agentId()),
                            MemoryErrorCode.FORBIDDEN);
                }
            } else {
                // Domain record adapters are enabled only when that domain has a real truth resolver.
                throw new MemoryException(MemoryErrorCode.FORBIDDEN);
            }
            verified.add(identity);
        } finally {
            visiting.remove(identity);
        }
    }
}
