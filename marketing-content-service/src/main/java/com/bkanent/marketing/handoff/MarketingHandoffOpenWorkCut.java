package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.a2a.workflow.MarketingSaveLineage.MarketingSave;
import com.bkanent.marketing.draft.MarketingSaveLineageReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.PublicationHandoffCaseLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target;
import com.bkanent.marketing.campaign.PublicationHandoffSingleQueueLossLedger;
import com.bkanent.marketing.campaign.PublicationHandoffListingQueueLossLedger;
import com.bkanent.marketing.campaign.PublicationRightsDispositionLedger;
import com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.SiteHandoffTarget;
import com.bkanent.marketing.campaign.PublicationVerificationQuery;
import com.bkanent.marketing.campaign.PublicationVerificationQuery.GroupQueueLossView;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Entry;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.EvidencePair;
import com.bkanent.marketing.handoff.MarketingHandoffScope.Scope;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 全库素材与已接未结账源的内部只读切片，不是正式交接、签收或全部未结的证明。 */
final class MarketingHandoffOpenWorkCut {
    private static final int DRAFT_LIMIT = 500;
    private final JdbcTemplate jdbc;
    private final ObjectMapper lineageJson = new ObjectMapper();
    private final MarketingHandoffScope gate;
    private final PublicationRightsDispositionLedger losses;
    private final TransactionTemplate mysqlSnapshot;
    private final TransactionTemplate h2Snapshot;
    private final TransactionTemplate fresh;

    MarketingHandoffOpenWorkCut(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.losses = new PublicationRightsDispositionLedger(jdbc);
        this.gate = new MarketingHandoffScope(new MarketingHandoffEvidenceLedger(jdbc, clock));
        var manager = new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        mysqlSnapshot = readOnly(manager, TransactionDefinition.ISOLATION_REPEATABLE_READ);
        h2Snapshot = readOnly(manager, TransactionDefinition.ISOLATION_SERIALIZABLE);
        fresh = readOnly(manager, TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    Cut read(long outgoing) {
        return observe(outgoing).cut();
    }

    Observation observe(long outgoing) {
        try {
            long department = MarketingHandoffScope.department();
            var authorized = Objects.requireNonNull(fresh.execute(tx -> new Authorized(gate.authorize(outgoing), snapshot())));
            long owner = authorized.scope().pair().subject().outgoing();
            var rows = Objects.requireNonNull(authorized.snapshot().execute(tx -> readSources(owner, authorized.scope().pair().subject().company(), department)));
            // 业务快照结束后用独立事务读最新证据，不让旧快照掩盖改派或撤岗。
            fresh.executeWithoutResult(tx -> gate.recheck(authorized.scope()));
            if (department != MarketingHandoffScope.department()) throw conflict();
            return new Observation(new Cut(authorized.scope().pair(), department, rows.rows()), rows.asOf());
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    Observation observeForReceiptAudit(Scope authorized, long department) {
        // 复核必须和受管回执共用一份数据库快照，不借用上一轮盘点事务的结论。
        if (!TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || !Integer.valueOf(TransactionDefinition.ISOLATION_SERIALIZABLE).equals(
                        TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                || MarketingHandoffScope.department() != department) throw conflict();
        var rows = readSources(authorized.pair().subject().outgoing(), authorized.pair().subject().company(), department);
        return new Observation(new Cut(authorized.pair(), department, rows.rows()), rows.asOf());
    }

    void requireCurrent(Cut previous) {
        if (previous == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        if (previous.department != MarketingHandoffScope.department()) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        // 素材、稿版、期限或投递状态变动，均不能复用旧清单。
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

    private SourceRead readSources(long owner, long company, long department) {
        var asOf = Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class)).toInstant();
        // 同一连接和事务快照读取全部账源，原期限也按同一个数据库时点分类。
        // 直接读素材账源，不拼已冻结的素材页，也不借用旧的素材快照号。
        var materials = MarketingHandoffMaterialCut.readSource(jdbc, owner);
        var drafts = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, owner, DRAFT_LIMIT);
        var listings = PublicationHandoffQueueLedger.read(jdbc, owner, department, asOf, asOf);
        var cases = PublicationHandoffCaseLedger.read(jdbc, owner, department, asOf);
        var targets = new HashSet<Target>();
        listings.forEach(row -> addTarget(targets, row.target()));
        cases.forEach(row -> addTarget(targets, row.target()));
        var siteLosses = losses.readSiteHandoff(owner, department, asOf);
        var groupQueueLosses = PublicationVerificationQuery.readGroupQueueLossHandoff(jdbc, owner, department, asOf);
        var singleQueueLosses = PublicationHandoffSingleQueueLossLedger.read(jdbc, owner, department, asOf);
        var listingQueueLosses = PublicationHandoffListingQueueLossLedger.read(jdbc, owner, department, asOf);
        assertDistinctQueueLosses(groupQueueLosses, singleQueueLosses, listingQueueLosses);
        return new SourceRead(asOf, new Rows(materials, drafts, listings, cases, siteLosses, groupQueueLosses,
                singleQueueLosses, listingQueueLosses,
                MarketingSaveLineageReader.readCurrentArchiveFacts(jdbc, lineageJson, owner, company, department, DRAFT_LIMIT),
                MarketingHandoffExternalResolution.read(jdbc,owner,department,asOf)));
    }

    static void assertDistinctQueueLosses(List<GroupQueueLossView> groups,
            List<PublicationHandoffSingleQueueLossLedger.Item> singles, List<PublicationHandoffListingQueueLossLedger.Item> listings) {
        // 图模式不是发布目标的身份；两来源同时报同账号同稿时不能各算一项。
        var keys = new HashSet<CaseLossKey>();
        for (var item : groups) if (!keys.add(new CaseLossKey(item.accountId(), item.draftId()))) throw conflict();
        for (var item : singles) {
            if (!keys.add(new CaseLossKey(item.target().accountId(), item.target().contentId()))) throw conflict();
        }
        for (var item : listings) {
            if (!keys.add(new CaseLossKey(item.target().accountId(), item.target().contentId()))) throw conflict();
        }
    }

    private record CaseLossKey(long account, String draft) { }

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

    private record SourceRead(Instant asOf, Rows rows) { }

    record Observation(Cut cut, Instant asOf) { }

    record Cut(EvidencePair pair, long department, Rows rows) { }

    record Rows(List<Entry> materials, List<HandoffDraft> drafts,
                List<PublicationHandoffQueueLedger.Item> listings, List<PublicationHandoffCaseLedger.Item> cases,
                List<SiteHandoffTarget> siteLosses, List<GroupQueueLossView> groupQueueLosses,
                List<PublicationHandoffSingleQueueLossLedger.Item> singleQueueLosses,
                List<PublicationHandoffListingQueueLossLedger.Item> listingQueueLosses, List<MarketingSave> workflowSaves,
                List<MarketingHandoffExternalResolution.Item> externalResolution) {
        Rows {
            materials = List.copyOf(materials);
            drafts = List.copyOf(drafts);
            listings = List.copyOf(listings);
            cases = List.copyOf(cases);
            siteLosses = List.copyOf(siteLosses);
            groupQueueLosses = List.copyOf(groupQueueLosses);
            singleQueueLosses = List.copyOf(singleQueueLosses);
            listingQueueLosses = List.copyOf(listingQueueLosses);
            workflowSaves = List.copyOf(workflowSaves);
            externalResolution = List.copyOf(externalResolution);
        }
    }
}
