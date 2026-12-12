package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Entry;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.EvidencePair;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Key;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Kind;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Subject;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Version;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 内部素材证据，不注册控制器或服务入口，也不签发接手权限。 */
final class MarketingHandoffMaterialCut {
    private static final int LIMIT = 500;
    private static final int MAX_PAYLOAD = 262144;
    private static final TypeReference<List<Entry>> ENTRIES = new TypeReference<>() { };
    private static final String READ = "SELECT * FROM marketing_handoff_material_cut WHERE assignment_ref=?";
    private final JdbcTemplate jdbc;
    private final MarketingHandoffEvidenceLedger evidence;
    private final ObjectMapper codec = new ObjectMapper();
    private final Clock clock;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;

    MarketingHandoffMaterialCut(JdbcTemplate jdbc, PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.clock = Objects.requireNonNull(clock);
        this.evidence = new MarketingHandoffEvidenceLedger(jdbc, clock);
        this.writes = transaction(transactions, false);
        this.reads = transaction(transactions, true);
    }

    private static TransactionTemplate transaction(PlatformTransactionManager manager, boolean readOnly) {
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setReadOnly(readOnly);
        return tx;
    }

    Summary capture(long outgoing) {
        return exec(writes, () -> {
            var scope = authorize(outgoing);
            var ref = scope.pair().assignment().key().ref();
            // 先读快照版本，再盘点；较早的读不能在新的快照之后借更高版本写入。
            var prior = latest(ref);
            var items = source(scope);
            var content = encode(items);
            var digest = digest(content);
            if (identical(prior, scope, items, digest)) {
                recheck(scope);
                var newest = latest(ref);
                if (newest == null || !newest.summary().ref().equals(prior.summary().ref())) throw conflict();
                return newest.summary();
            }
            long version = prior == null ? 1 : Math.incrementExact(prior.summary().ref().version());
            var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            var pair = scope.pair();
            var subject = pair.subject();
            recheck(scope);
            try {
                // 共用原指派槽的下一快照版；并发不覆盖原快照，也不能把换人的版本当成同一次。
                jdbc.update("""
                        INSERT INTO marketing_handoff_material_cut
                           (assignment_ref,cut_version,assignment_version,duty_ref,duty_version,
                            company_id,outgoing_user_id,receiver_user_id,receiver_broker_id,
                            item_count,item_hash,item_json,observed_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, ref.toString(), version, pair.assignment().version(), pair.duty().key().ref().toString(),
                        pair.duty().version(), subject.company(), subject.outgoing(), subject.receiver(), subject.broker(),
                        items.size(), digest, content, Timestamp.from(now));
            } catch (DuplicateKeyException raced) {
                var winner = latest(ref);
                if (!identical(winner, scope, items, digest)) throw conflict();
                recheck(scope);
                return winner.summary();
            }
            recheck(scope);
            return new Summary(new CutRef(ref, version), items.size(), digest, now);
        });
    }

    Page page(long outgoing, CutRef ref, String after, int limit) {
        if (limit < 1 || limit > 50 || after != null && !MarketingOwnedMaterialInventory.validRef(after)) throw invalid();
        return exec(reads, () -> {
            var scope = authorize(outgoing);
            var stored = load(scope, ref);
            int start = 0;
            if (after != null) {
                while (start < stored.items().size() && !stored.items().get(start).ref().equals(after)) start++;
                if (start == stored.items().size()) throw invalid();
                start++;
            }
            // 游标只能继续同一份已保存的完整切片；随后新上传的图不插入旧页。
            int end = Math.min(start + limit, stored.items().size());
            var page = List.copyOf(stored.items().subList(start, end));
            recheck(scope);
            return new Page(stored.summary(), page, end == stored.items().size() ? null : page.get(page.size() - 1).ref());
        });
    }

    Recheck compare(long outgoing, CutRef ref) {
        return compareCut(outgoing, ref).status();
    }

    MarketingHandoffIntegrity.Inventory partialInventory(long outgoing, CutRef ref) {
        var proof = compareCut(outgoing, ref);
        if (proof.status() != Recheck.CURRENT_MATERIAL_ONLY) throw conflict();
        var stored = proof.stored();
        var rows = stored.items().stream().map(item -> new MarketingHandoffIntegrity.Item(
                MarketingHandoffIntegrity.Kind.MATERIAL, item.ref(), digest(encode(item)))).toList();
        // 只提供素材域证据，禁止把这份快照冒充全部未结工作或正式交接完成。
        return new MarketingHandoffIntegrity.Inventory(ref.assignment().toString(), ref.version(), outgoing,
                true, false, stored.summary().observedAt(), proof.validUntil(), rows);
    }

    private Compared compareCut(long outgoing, CutRef ref) {
        return exec(reads, () -> {
            var scope = authorize(outgoing);
            var stored = load(scope, ref);
            var current = source(scope);
            var latest = latest(ref.assignment());
            if (latest == null) throw corrupt();
            var status = !latest.summary().ref().equals(ref) ? Recheck.SUPERSEDED
                    : !stored.items().equals(current) ? Recheck.MATERIAL_CHANGED : Recheck.CURRENT_MATERIAL_ONLY;
            var until = recheck(scope);
            return new Compared(status, stored, until);
        });
    }

    private List<Entry> source(Scope scope) {
        // 单次数据库一致读取得三类全量素材，超过安全上限时明确不出具快照，不截断当作完整。
        var entries = MarketingOwnedMaterialInventory.read(jdbc, scope.pair().subject().outgoing(), null, LIMIT + 1);
        if (entries.size() > LIMIT) throw conflict();
        ensureOrder(entries);
        return entries;
    }

    private Stored load(Scope scope, CutRef ref) {
        if (ref == null || ref.assignment() == null || ref.version() < 1) throw invalid();
        if (!scope.pair().assignment().key().ref().equals(ref.assignment())) throw denied();
        var stored = jdbc.query(READ + " AND cut_version=?", this::row, ref.assignment().toString(), ref.version())
                .stream().findFirst().orElseThrow(MarketingHandoffMaterialCut::conflict);
        if (!stored.pair().equals(scope.pair())) throw conflict();
        return stored;
    }

    private Stored latest(UUID ref) {
        return jdbc.query(READ + " ORDER BY cut_version DESC LIMIT 1", this::row, ref.toString())
                .stream().findFirst().orElse(null);
    }

    private Stored row(ResultSet rs, int number) throws SQLException {
        try {
            var assignment = UUID.fromString(rs.getString("assignment_ref"));
            var duty = UUID.fromString(rs.getString("duty_ref"));
            var ref = new CutRef(assignment, rs.getLong("cut_version"));
            var pair = new EvidencePair(new Version(new Key(Kind.ASSIGNMENT, assignment), rs.getLong("assignment_version")),
                    new Version(new Key(Kind.DUTY, duty), rs.getLong("duty_version")),
                    new Subject(rs.getLong("company_id"), rs.getLong("outgoing_user_id"), rs.getLong("receiver_user_id"),
                            rs.getLong("receiver_broker_id")));
            var summary = new Summary(ref, rs.getInt("item_count"), rs.getString("item_hash"),
                    rs.getTimestamp("observed_at").toInstant());
            var payload = rs.getString("item_json");
            if (payload == null || payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD
                    || !summary.digest().equals(digest(payload))) throw corrupt();
            var items = codec.readValue(payload, ENTRIES);
            if (items == null || items.size() != summary.count() || items.size() > LIMIT) throw corrupt();
            ensureOrder(items);
            return new Stored(summary, pair, List.copyOf(items));
        } catch (JsonProcessingException | IllegalArgumentException malformed) {
            throw corrupt();
        }
    }

    private static boolean identical(Stored prior, Scope scope, List<Entry> items, String digest) {
        return prior != null && prior.pair().equals(scope.pair())
                && prior.summary().digest().equals(digest) && prior.items().equals(items);
    }

    private static void ensureOrder(List<Entry> entries) {
        var ids = new HashSet<UUID>();
        String previous = "";
        for (var entry : entries) {
            if (entry == null || entry.ref().compareTo(previous) <= 0 || !ids.add(entry.id())) throw corrupt();
            previous = entry.ref();
        }
    }

    private Scope authorize(long outgoing) {
        var caller = administrator();
        if (outgoing < 1) throw invalid();
        var pair = evidence.findCanonicalPair(caller.company(), outgoing).orElseThrow(MarketingHandoffMaterialCut::denied);
        if (pair.subject().receiver() == caller.actor()) throw denied();
        return new Scope(caller, pair);
    }

    private Instant recheck(Scope scope) {
        if (!scope.admin().equals(administrator())) throw denied();
        var pair = scope.pair();
        var a = evidence.latest(pair.assignment().key()).orElseThrow(MarketingHandoffMaterialCut::conflict);
        var d = evidence.latest(pair.duty().key()).orElseThrow(MarketingHandoffMaterialCut::conflict);
        if (a.version() != pair.assignment().version() || d.version() != pair.duty().version()
                || !evidence.matchesCurrentPair(pair.assignment(), pair.duty(), pair.subject())) throw conflict();
        return a.until().isBefore(d.until()) ? a.until() : d.until();
    }

    private static Admin administrator() {
        AuthzRequestScope.requireOperation(MarketingHandoffStation.ASSIGN);
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        long actor = AuthzRequestScope.actorId();
        if (actor < 1 || company == null || company < 1) throw denied();
        return new Admin(actor, company);
    }

    private String encode(Object value) {
        try {
            var json = codec.writeValueAsString(value);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD) throw conflict();
            return json;
        } catch (JsonProcessingException malformed) {
            throw corrupt();
        }
    }

    private static String digest(String value) {
        return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));
    }

    private static <T> T exec(TransactionTemplate tx, Supplier<T> operation) {
        try {
            return tx.execute(status -> operation.get());
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static DataRetrievalFailureException corrupt() {
        return new DataRetrievalFailureException("素材快照或账源不完整");
    }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    enum Recheck { CURRENT_MATERIAL_ONLY, MATERIAL_CHANGED, SUPERSEDED }
    record CutRef(UUID assignment, long version) { }
    record Summary(CutRef ref, int count, String digest, Instant observedAt) { }
    record Page(Summary summary, List<Entry> items, String nextAfter) { }
    private record Stored(Summary summary, EvidencePair pair, List<Entry> items) { }
    private record Compared(Recheck status, Stored stored, Instant validUntil) { }
    private record Admin(long actor, long company) { }
    private record Scope(Admin admin, EvidencePair pair) { }
}
