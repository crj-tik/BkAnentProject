package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.PublicationHandoffCaseLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.EvidencePair;
import com.bkanent.marketing.handoff.MarketingHandoffScope.Scope;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 三个未结账源的内部只读切片，不是正式交接、签收或整库完整性证明。 */
final class MarketingHandoffOpenWorkCut {
    private static final int DRAFT_LIMIT = 500;
    private final JdbcTemplate jdbc;
    private final MarketingHandoffScope gate;
    private final TransactionTemplate mysqlSnapshot;
    private final TransactionTemplate h2Snapshot;
    private final TransactionTemplate fresh;

    MarketingHandoffOpenWorkCut(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.gate = new MarketingHandoffScope(new MarketingHandoffEvidenceLedger(jdbc, clock));
        var manager = new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        mysqlSnapshot = readOnly(manager, TransactionDefinition.ISOLATION_REPEATABLE_READ);
        h2Snapshot = readOnly(manager, TransactionDefinition.ISOLATION_SERIALIZABLE);
        fresh = readOnly(manager, TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    Cut read(long outgoing) {
        try {
            long department = MarketingHandoffScope.department();
            var authorized = Objects.requireNonNull(fresh.execute(tx -> new Authorized(gate.authorize(outgoing), snapshot())));
            var rows = Objects.requireNonNull(authorized.snapshot().execute(tx -> readSources(outgoing, department)));
            // 业务快照结束后用独立事务读最新证据，不让旧快照掩盖改派或撤岗。
            fresh.executeWithoutResult(tx -> gate.recheck(authorized.scope()));
            if (department != MarketingHandoffScope.department()) throw conflict();
            return new Cut(authorized.scope().pair(), department, rows);
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    void requireCurrent(Cut previous) {
        if (previous == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        if (previous.department != MarketingHandoffScope.department()) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        // 旧稿、待办过期或已占用均须基于新盘点处理，不允许将旧清单当作当前证据。
        if (!previous.equals(read(previous.pair.subject().outgoing()))) throw conflict();
    }

    private TransactionTemplate snapshot() {
        var product = Objects.requireNonNull(jdbc.execute((ConnectionCallback<String>)
                connection -> connection.getMetaData().getDatabaseProductName()));
        // MySQL InnoDB 的可重复读共享快照；H2 同级别不能固定后续首次访问的表。
        return switch (product) {
            case "MySQL" -> mysqlSnapshot;
            case "H2" -> h2Snapshot;
            default -> throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        };
    }

    private Rows readSources(long owner, long department) {
        var asOf = Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class)).toInstant();
        // 同一连接和事务快照读取全部账源，原期限也按同一个数据库时点分类。
        var drafts = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, owner, DRAFT_LIMIT);
        var listings = PublicationHandoffQueueLedger.read(jdbc, owner, department, asOf, asOf);
        var cases = PublicationHandoffCaseLedger.read(jdbc, owner, department, asOf);
        var targets = new HashSet<Target>();
        listings.forEach(row -> addTarget(targets, row.target()));
        cases.forEach(row -> addTarget(targets, row.target()));
        return new Rows(drafts, listings, cases);
    }

    private static void addTarget(HashSet<Target> targets, Target target) {
        // 两个账源对同一个真实目标同时报未结是矛盾，不能重复计数或随意丢一项。
        if (!targets.add(target)) throw conflict();
    }

    private static TransactionTemplate readOnly(DataSourceTransactionManager manager, int isolation) {
        var tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(isolation);
        tx.setReadOnly(true);
        return tx;
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    private record Authorized(Scope scope, TransactionTemplate snapshot) { }

    record Cut(EvidencePair pair, long department, Rows rows) { }

    record Rows(List<HandoffDraft> drafts, List<PublicationHandoffQueueLedger.Item> listings,
                List<PublicationHandoffCaseLedger.Item> cases) {
        Rows {
            drafts = List.copyOf(drafts);
            listings = List.copyOf(listings);
            cases = List.copyOf(cases);
        }
    }
}
