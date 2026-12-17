package com.bkanent.marketing.handoff;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 仅供内部落账和回读。没有 Spring Bean、HTTP 或 RPC 入口；
 * 登记主体的签名、组织范围和专项权限须由未来的受信调用方校验。
 */
final class MarketingHandoffEvidenceLedger {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    MarketingHandoffEvidenceLedger(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.clock = Objects.requireNonNull(clock);
    }

    JdbcTemplate jdbc() { return jdbc; }

    void record(Key key, long previousVersion, Subject subject, long administrator, String code,
                Instant validFrom, Instant expiresAt) {
        record(key, previousVersion, subject, administrator, code, validFrom, expiresAt, false);
    }

    void recordCanonical(Kind kind, long previousVersion, Subject subject, long administrator, String code,
                         Instant validFrom, Instant expiresAt) {
        Objects.requireNonNull(subject);
        record(canonicalKey(kind, subject.company(), kind == Kind.ASSIGNMENT ? subject.outgoing() : subject.receiver()),
                previousVersion, subject, administrator, code, validFrom, expiresAt, true);
    }

    private void record(Key key, long previousVersion, Subject subject, long administrator, String code,
                        Instant validFrom, Instant expiresAt, boolean canonical) {
        validate(key, subject, administrator, code);
        Instant from = time(validFrom);
        Instant until = time(expiresAt);
        Instant now = time(clock.instant());
        // 在岗核实不预签未来观察；两类证据都不能补登记已经到期的许可。
        if (!from.isBefore(until) || !now.isBefore(until) || (key.kind() == Kind.DUTY && from.isAfter(now))) {
            throw new IllegalArgumentException("invalid evidence period");
        }
        var old = latest(key).orElse(null);
        if (canonical && old != null) {
            // 只能在原组织主体槽追加新一版；换接手人不是创建另一份可并行使用的指派。
            Subject before = old.subject();
            boolean sameSlot = before.company() == subject.company()
                    && (key.kind() == Kind.ASSIGNMENT ? before.outgoing() == subject.outgoing()
                            : before.receiver() == subject.receiver());
            if (!sameSlot || old.version() != previousVersion || now.isBefore(old.recorded())) throw new Conflict();
        } else {
            requireCurrent(old, previousVersion, subject, now);
        }
        append(key, previousVersion, subject, administrator, code, from, until, now, false);
    }

    void revoke(Key key, long previousVersion, Subject subject, long administrator, String reasonCode) {
        validate(key, subject, administrator, reasonCode);
        var old = latest(key).orElseThrow(Conflict::new);
        Instant now = time(clock.instant());
        requireCurrent(old, previousVersion, subject, now);
        // 撤回只追加当前种类的一版，不覆盖其他台账或历史。
        append(key, previousVersion, subject, administrator, reasonCode, old.from(), old.until(), now, true);
    }

    Optional<Evidence> latest(Key key) {
        return jdbc.query("""
                SELECT * FROM marketing_handoff_evidence
                WHERE evidence_kind=? AND evidence_ref=?
                ORDER BY evidence_version DESC LIMIT 1
                """, (rs, row) -> new Evidence(key, rs.getLong("evidence_version"),
                        new Subject(rs.getLong("company_id"), rs.getLong("outgoing_user_id"),
                                rs.getLong("receiver_user_id"), rs.getLong("receiver_broker_id")),
                        rs.getLong("administrator_id"), rs.getString("evidence_code"),
                        rs.getTimestamp("valid_from").toInstant(), rs.getTimestamp("expires_at").toInstant(),
                        rs.getTimestamp("recorded_at").toInstant(), rs.getBoolean("revoked")),
                key.kind().name(), key.ref().toString()).stream().findFirst();
    }

    boolean matchesCurrentPair(Version assignment, Version duty, Subject expected) {
        if (assignment == null || duty == null || expected == null
                || assignment.key().kind() != Kind.ASSIGNMENT || duty.key().kind() != Kind.DUTY
                || assignment.version() < 1 || duty.version() < 1 || !expected.valid(Kind.ASSIGNMENT)) return false;
        var now = Timestamp.from(time(clock.instant()));
        // 同一次查询只认两项当前精确版本，同公司、同一人员和经纪号；旧版不能因新证据撤回而复活。
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT COUNT(*)=1
                FROM marketing_handoff_evidence a
                JOIN marketing_handoff_evidence d ON d.company_id=a.company_id AND d.receiver_user_id=a.receiver_user_id
                    AND d.receiver_broker_id=a.receiver_broker_id AND d.evidence_kind='DUTY'
                WHERE a.evidence_kind='ASSIGNMENT' AND a.evidence_ref=? AND a.evidence_version=?
                    AND d.evidence_ref=? AND d.evidence_version=?
                    AND a.company_id=? AND a.outgoing_user_id=? AND a.receiver_user_id=? AND a.receiver_broker_id=?
                    AND a.revoked=FALSE AND d.revoked=FALSE
                    AND a.recorded_at<=? AND d.recorded_at<=?
                    AND a.valid_from<=? AND a.expires_at>? AND d.valid_from<=? AND d.expires_at>?
                    AND NOT EXISTS (SELECT 1 FROM marketing_handoff_evidence n
                        WHERE n.evidence_kind=a.evidence_kind AND n.evidence_ref=a.evidence_ref
                            AND n.evidence_version>a.evidence_version)
                    AND NOT EXISTS (SELECT 1 FROM marketing_handoff_evidence n
                        WHERE n.evidence_kind=d.evidence_kind AND n.evidence_ref=d.evidence_ref
                            AND n.evidence_version>d.evidence_version)
                """, Boolean.class, assignment.key().ref().toString(), assignment.version(),
                duty.key().ref().toString(), duty.version(), expected.company(), expected.outgoing(),
                expected.receiver(), expected.broker(), now, now, now, now, now, now));
    }

    Optional<EvidencePair> findCanonicalPair(long company, long outgoing) {
        var assignment = latest(canonicalKey(Kind.ASSIGNMENT, company, outgoing));
        if (assignment.isEmpty()) return Optional.empty();
        Evidence a = assignment.orElseThrow();
        var duty = latest(canonicalKey(Kind.DUTY, company, a.subject().receiver()));
        if (duty.isEmpty()) return Optional.empty();
        Evidence d = duty.orElseThrow();
        var av = new Version(a.key(), a.version());
        var dv = new Version(d.key(), d.version());
        return matchesCurrentPair(av, dv, a.subject()) ? Optional.of(new EvidencePair(av, dv, a.subject())) : Optional.empty();
    }

    static Key canonicalKey(Kind kind, long company, long anchorUser) {
        if (company < 1 || anchorUser < 1) throw new IllegalArgumentException("invalid evidence slot");
        // 两个完整正整数分别占 UUID 的两半，证据类型另作主键的一部分，避免拼接歧义。
        return new Key(kind, new UUID(company, anchorUser));
    }

    record EvidencePair(Version assignment, Version duty, Subject subject) { }

    private void append(Key key, long previous, Subject who, long admin, String code, Instant from, Instant until,
                        Instant now, boolean revoked) {
        try {
            // 同一旧版的并发写入共用下一版唯一键；只能有一次成功，不能自动改用更新版本。
            jdbc.update("""
                    INSERT INTO marketing_handoff_evidence(evidence_kind,evidence_ref,evidence_version,
                        company_id,outgoing_user_id,receiver_user_id,receiver_broker_id,
                        administrator_id,evidence_code,valid_from,expires_at,recorded_at,revoked)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, key.kind().name(), key.ref().toString(), Math.incrementExact(previous),
                    who.company(), who.outgoing(), who.receiver(), who.broker(), admin, code,
                    Timestamp.from(from), Timestamp.from(until), Timestamp.from(now), revoked);
        } catch (DuplicateKeyException conflict) {
            throw new Conflict();
        }
    }

    private static void requireCurrent(Evidence old, long previous, Subject who, Instant now) {
        if (previous < 0 || (old == null ? previous != 0
                : old.version() != previous || old.revoked() || !old.subject().equals(who) || now.isBefore(old.recorded()))) {
            throw new Conflict();
        }
    }

    private static void validate(Key key, Subject subject, long administrator, String code) {
        if (key == null || subject == null || !subject.valid(key.kind()) || administrator < 1
                || administrator == subject.receiver() || code == null || !code.matches("[A-Za-z0-9._:-]{1,96}")) {
            throw new IllegalArgumentException("invalid evidence subject");
        }
    }

    private static Instant time(Instant value) {
        if (value == null) throw new IllegalArgumentException("missing evidence time");
        return value.truncatedTo(ChronoUnit.MICROS);
    }

    enum Kind { ASSIGNMENT, DUTY }

    record Key(Kind kind, UUID ref) {
        Key { Objects.requireNonNull(kind); Objects.requireNonNull(ref); }
    }

    record Version(Key key, long version) {
        Version { Objects.requireNonNull(key); }
    }

    record Subject(long company, long outgoing, long receiver, long broker) {
        boolean valid(Kind kind) {
            return company > 0 && receiver > 0 && broker > 0
                    && (kind == Kind.DUTY ? outgoing == 0 : outgoing > 0 && outgoing != receiver);
        }
    }

    record Evidence(Key key, long version, Subject subject, long administrator, String code,
                    Instant from, Instant until, Instant recorded, boolean revoked) { }

    static final class Conflict extends IllegalStateException {
        Conflict() { super("交接证据版本已变化、已撤回或范围不符"); }
    }
}
