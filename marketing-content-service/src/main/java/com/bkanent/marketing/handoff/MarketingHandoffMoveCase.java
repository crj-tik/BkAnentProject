package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.MarketingHandoffEffectiveMove;
import com.bkanent.common.authz.MarketingHandoffIdentityCommand;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅由站内专项登记调用，保证同一真实事件只绑定一单；无 Spring、HTTP 或 RPC 注册。 */
final class MarketingHandoffMoveCase {
    private final MarketingHandoffEvidenceLedger ledger;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Instant activation;
    private final TransactionTemplate tx;

    MarketingHandoffMoveCase(MarketingHandoffEvidenceLedger ledger,Clock clock,Instant activation) {
        this.ledger=Objects.requireNonNull(ledger);
        this.jdbc=ledger.jdbc();
        this.clock=Objects.requireNonNull(clock);
        this.activation=Objects.requireNonNull(activation);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        tx.setTimeout(4);
    }
    boolean owns(MarketingHandoffEvidenceLedger candidate) { return ledger==candidate; }

    UUID bind(MarketingHandoffIdentityCommand command,MarketingHandoffEffectiveMove.Locator locator,
            MarketingHandoffEffectiveMove.Fact fact,long assigner,long broker,Runnable stillVerified) {
        if (fact.effectiveAt().isBefore(activation) || !fact.event().equals(locator.event()) || fact.outgoing()!=command.outgoing()) throw conflict();
        long receiver=command.receiver(), version=Math.incrementExact(command.expectedVersion());
        var subject=new MarketingHandoffEvidenceLedger.Subject(fact.company(),fact.outgoing(),receiver,broker);
        var assignment=MarketingHandoffEvidenceLedger.canonicalKey(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,fact.company(),fact.outgoing());
        var duty=MarketingHandoffEvidenceLedger.canonicalKey(MarketingHandoffEvidenceLedger.Kind.DUTY,fact.company(),receiver);
        var av=new MarketingHandoffEvidenceLedger.Version(assignment,version);
        var dv=new MarketingHandoffEvidenceLedger.Version(duty,locator.dutyVersion());
        try {
            return Objects.requireNonNull(tx.execute(status->{
                stillVerified.run();
                var at=clock.instant();
                var d=ledger.latest(duty).orElseThrow(MarketingHandoffMoveCase::conflict);
                // 接手在岗证必须是同一事件经专项核实的新证；不拿别案在岗、撤回或未来生效版本补齐。
                if (d.version()!=dv.version() || d.revoked() || d.recorded().isBefore(fact.effectiveAt()) || d.recorded().isAfter(at)
                        || at.isBefore(d.from()) || !at.isBefore(d.until()) || d.subject().company()!=fact.company()
                        || d.subject().receiver()!=receiver || d.subject().broker()!=broker
                        || !d.code().equals(MarketingHandoffEffectiveMove.dutyCode(fact.event()))) throw conflict();
                String hash=AuthzCanonicalHash.bodyHash(String.join("\n","bkanent:new-effective-move-case-v1",
                    AuthzCanonicalHash.bodyHash(command.ingressBody()),fact.event().toString(),Long.toString(fact.company()),
                    Long.toString(fact.originalStore()),Long.toString(fact.originalMembership()),Long.toString(fact.originalBusinessStore()),
                    Long.toString(fact.originalMappingRevision()),Long.toString(fact.destinationStore()),Long.toString(fact.destinationMembership()),
                    fact.effectiveAt().toString(),Long.toString(assigner),Long.toString(broker),Long.toString(d.administrator()))
                    .getBytes(StandardCharsets.US_ASCII));
                var prior=jdbc.query("SELECT case_ref,scope_hash FROM marketing_handoff_move_case WHERE auth_event_id=? FOR UPDATE",
                        (r,n)->new Recorded(UUID.fromString(r.getString(1)),r.getString(2)),fact.event().toString());
                if (!prior.isEmpty()) {
                    if (prior.size()!=1 || !hash.equals(prior.get(0).hash()) || !ledger.matchesCurrentPair(av,dv,subject)) throw conflict();
                    stillVerified.run();
                    return prior.get(0).ref();
                }
                // 原流水追加和新案号同事务；同一事件或同一指派版本不生成第二单。
                ledger.recordCanonical(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,command.expectedVersion(),subject,assigner,
                        command.evidenceCode(),command.validFrom(),command.expiresAt());
                if (!ledger.matchesCurrentPair(av,dv,subject)) throw conflict();
                UUID ref=UUID.randomUUID();
                int inserted=jdbc.update("""
                        INSERT INTO marketing_handoff_move_case(auth_event_id,case_ref,company_id,outgoing_user_id,original_store_id,
                            original_membership_id,receiver_user_id,assignment_kind,assignment_ref,assignment_version,duty_kind,duty_ref,
                            duty_version,assigner_user_id,duty_verifier_user_id,scope_hash,created_at)
                        VALUES(?,?,?,?,?,?,?,'ASSIGNMENT',?,?,'DUTY',?,?,?,?,?,?)
                        """,fact.event().toString(),ref.toString(),fact.company(),fact.outgoing(),fact.originalStore(),fact.originalMembership(),
                        receiver,assignment.ref().toString(),version,duty.ref().toString(),dv.version(),assigner,d.administrator(),hash,Timestamp.from(at));
                if (inserted!=1) throw conflict();
                stillVerified.run();
                return ref;
            }));
        } catch (MarketingHandoffEvidenceLedger.Conflict | org.springframework.dao.DuplicateKeyException collision) { throw conflict(); }
        catch (DataAccessException | TransactionException failure) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private record Recorded(UUID ref,String hash) { }
}
