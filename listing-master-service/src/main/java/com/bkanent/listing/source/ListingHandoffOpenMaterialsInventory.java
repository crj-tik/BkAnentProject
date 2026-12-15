package com.bkanent.listing.source;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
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
        return readCurrent((scope,snapshot) -> snapshot, blocked());
    }

    HandoffFinalizeCaseEvidence.ListingProof proveSourceCase(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingKeyId, java.security.PublicKey marketing, String keyId, java.security.PrivateKey signer,
            java.time.Clock clock) {
        var caseScope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingKeyId,marketing,clock.instant());
        if (!"listing-master-service".equals(AuthzRequestScope.requireCurrent().context().audience())
                || caseScope.outgoing()!=AuthzRequestScope.actorId()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var proof=readCurrent((scope,snapshot) -> {
            // 不把请求表面上的门店当证据，引用同截点实际存在、确切受信的原草稿冻结映射。
            if (scope.companyId()!=caseScope.company() || snapshot.drafts().size()!=1) return null;
            var draft=snapshot.drafts().get(0);
            var references=jdbc.query("""
                    SELECT attributed_membership_id FROM listing_signing_draft_day_store_origin
                    WHERE draft_id=? AND actor_user_id=? AND company_id=? AND attributed_store_org_id=?
                        AND attributed_store_business_id=? AND attributed_mapping_version=? AND business_date=?
                    """,(r,n)->r.getLong(1),draft.draftId(),scope.actorId(),scope.companyId(),scope.storeOrgId(),
                    scope.storeBusinessId(),draft.attributedMappingVersion(),java.sql.Date.valueOf(draft.businessDate()));
            if (references.size()!=1) return null;
            // 跨域只带整体摘要和确切范围，不发各案件、客户资料、会话或详细列表。
            var canonical=new java.util.ArrayList<String>();
            for (var d:snapshot.drafts()) canonical.add("D:"+d.draftId()+":"+d.listingId()+":"+d.listingVersion()+":"+d.businessDate());
            for (var r:snapshot.returnedSignings()) canonical.add("S:"+r.signingId()+":"+r.returnId()+":"+r.materialRevision()+":"+r.digest());
            for (var t:snapshot.returnedTransfers()) canonical.add("T:"+t.signingId()+":"+t.returnId()+":"+t.submissionId()+":"+t.evidenceRevision());
            canonical.sort(String::compareTo);
            var store=new HandoffFinalizeCaseEvidence.Store(scope.storeOrgId(),scope.storeBusinessId(),
                    draft.attributedMappingVersion(),references.get(0),draft.businessDate().toString(),
                    AuthzCanonicalHash.bodyHash(String.join("\n",canonical).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingKeyId,marketing,clock.instant());
            return HandoffFinalizeCaseEvidence.issueListing(department,store,keyId,signer);
        },null);
        if (proof==null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return proof;
    }

    private <T> T readCurrent(java.util.function.BiFunction<ListingHandoffSigningDraftFacts.StoreScope,Snapshot,T> project,T unavailable) {
        // 只接收已经验证的认证上下文；部门身份不能代替两个精确门店标识，别的经办也不能传入。
        AuthzRequestScope.requireOperation("listing.read");
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        Long storeOrg = AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY);
        Long store = AuthzRequestScope.businessIdentity("STORE");
        if (company == null || storeOrg == null || store == null) return unavailable;
        var scope = new ListingHandoffSigningDraftFacts.StoreScope(company, storeOrg, store, actor, broker);
        try {
            var result = read.execute(status -> {
                // Connector/J 已在建事务时把 JDBC 只读传播到 MySQL；额外的 SET 会被只读连接拒绝。
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only", Boolean.class))) return unavailable;
                // 同一数据库、同一个受限事务快照；任何源不全都不返回部分明细。
                var draft = drafts.inspect(scope);
                if (draft.blocked()) return unavailable;
                var signing = signings.inspect(scope);
                if (signing.blocked()) return unavailable;
                var transfer = transfers.inspect(scope);
                if (transfer.blocked()) return unavailable;
                return project.apply(scope,new Snapshot(false, draft.items(), signing.items(), transfer.items()));
            });
            AuthzRequestScope.requireCurrent();
            return result == null ? unavailable : result;
        } catch (DataAccessException | TransactionException failed) {
            // 超时、隔离冲突或数据库不可达只表示未证，不能冒充空盘点。
            return unavailable;
        }
    }

    private static Snapshot blocked() { return new Snapshot(true, List.of(), List.of(), List.of()); }

    record Snapshot(boolean blocked, List<ListingHandoffSigningDraftFacts.Item> drafts,
                    List<ListingHandoffReturnedSigningFacts.Item> returnedSignings,
                    List<ListingHandoffReturnedTransferFacts.Item> returnedTransfers) { }
}
