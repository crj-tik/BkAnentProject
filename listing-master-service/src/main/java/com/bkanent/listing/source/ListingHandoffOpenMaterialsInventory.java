package com.bkanent.listing.source;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzRequestScope;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 三类 Listing 只读证据，不是 Listing 全量证明，也不授予旁人或正式办结权限。 */
final class ListingHandoffOpenMaterialsInventory {
    private final JdbcTemplate jdbc;
    private final ListingHandoffSigningDraftFacts drafts;
    private final ListingHandoffReturnedSigningFacts signings;
    private final ListingHandoffReturnedTransferFacts transfers;
    private final TransactionTemplate read;

    ListingHandoffOpenMaterialsInventory(JdbcTemplate jdbc) {
        var datasource = Objects.requireNonNull(jdbc.getDataSource());
        var manager = new DataSourceTransactionManager(datasource);
        this.jdbc = jdbc;
        this.read = new TransactionTemplate(manager);
        this.read.setReadOnly(true);
        this.read.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        this.read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.read.setTimeout(4);
        this.drafts = new ListingHandoffSigningDraftFacts(jdbc);
        this.signings = new ListingHandoffReturnedSigningFacts(jdbc);
        this.transfers = new ListingHandoffReturnedTransferFacts(jdbc);
    }

    Snapshot inspectCurrentBroker() {
        // 只接收已经验证的认证上下文；部门身份不能代替两个精确门店标识，别的经办也不能传入。
        AuthzRequestScope.requireOperation("listing.read");
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        Long storeOrg = AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY);
        Long store = AuthzRequestScope.businessIdentity("STORE");
        if (company == null || storeOrg == null || store == null) return blocked();
        var scope = new ListingHandoffSigningDraftFacts.StoreScope(company, storeOrg, store, actor, broker);
        try {
            var result = read.execute(status -> {
                // Connector/J 已在建事务时把 JDBC 只读传播到 MySQL；额外的 SET 会被只读连接拒绝。
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only", Boolean.class))) return blocked();
                // 同一数据库、同一个受限事务快照；任何源不全都不返回部分明细。
                var draft = drafts.inspect(scope);
                if (draft.blocked()) return blocked();
                var signing = signings.inspect(scope);
                if (signing.blocked()) return blocked();
                var transfer = transfers.inspect(scope);
                if (transfer.blocked()) return blocked();
                return new Snapshot(false, draft.items(), signing.items(), transfer.items());
            });
            AuthzRequestScope.requireCurrent();
            return result == null ? blocked() : result;
        } catch (DataAccessException | TransactionException unavailable) {
            // 超时、隔离冲突或数据库不可达只表示未证，不能冒充空盘点。
            return blocked();
        }
    }

    private static Snapshot blocked() { return new Snapshot(true, List.of(), List.of(), List.of()); }

    record Snapshot(boolean blocked, List<ListingHandoffSigningDraftFacts.Item> drafts,
                    List<ListingHandoffReturnedSigningFacts.Item> returnedSignings,
                    List<ListingHandoffReturnedTransferFacts.Item> returnedTransfers) { }
}
