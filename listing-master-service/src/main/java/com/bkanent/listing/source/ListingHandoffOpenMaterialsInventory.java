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

/** Listing 基础未结切片的只读证据，不是 Listing 全量证明，也不授予旁人或正式办结权限。 */
final class ListingHandoffOpenMaterialsInventory {
    private final JdbcTemplate jdbc;
    private final ListingHandoffSigningDraftFacts drafts;
    private final ListingHandoffReturnedSigningFacts signings;
    private final ListingHandoffReturnedTransferFacts transfers;
    private final ListingHandoffPendingSigningFacts pendingSignings;
    private final ListingHandoffFormalAppointmentFacts formalAppointments;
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
        this.pendingSignings = new ListingHandoffPendingSigningFacts(jdbc);
        this.formalAppointments = new ListingHandoffFormalAppointmentFacts(jdbc);
    }

    Snapshot inspectCurrentBroker() {
        return readCurrent((scope,snapshot) -> snapshot,blocked(),false);
    }

    Snapshot inspectCurrentBrokerWithFormalAppointments() {
        // 现本人正式预约读取和 Listing 盘点权限均须具备；旧案卷读票不能隐式加这个域。
        AuthzRequestScope.requireOperation(com.bkanent.listing.service.ListingAppointmentLifecycleService.READ);
        return readCurrent((scope,snapshot) -> {
            AuthzRequestScope.requireOperation(com.bkanent.listing.service.ListingAppointmentLifecycleService.READ);
            return snapshot;
        },blocked(),true);
    }

    HandoffFinalizeCaseEvidence.ListingProof proveSourceCase(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingKeyId, java.security.PublicKey marketing, String keyId, java.security.PrivateKey signer,
            java.time.Clock clock) {
        var caseScope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingKeyId,marketing,clock.instant());
        if (!"listing-master-service".equals(AuthzRequestScope.requireCurrent().context().audience())
                || caseScope.outgoing()!=AuthzRequestScope.actorId()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var store=readCurrent((scope,snapshot) -> frozenStore(department,marketingKeyId,marketing,clock,scope,snapshot),null,false);
        if (store==null) throw unavailable();
        return HandoffFinalizeCaseEvidence.issueListing(department,store,keyId,signer);
    }

    HandoffFinalizeCaseEvidence.ListingProof proveDepartedCase(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingKeyId,java.security.PublicKey marketing,HandoffFinalizeCaseEvidence.ReadPermit permit,
            String authKeyId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,
            ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || marketing.equals(auth) || live==null) throw unavailable();
        var caseScope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingKeyId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyReadPermit(department,permit,authKeyId,auth,clock.instant());
        requireLive(permit,marketingKeyId,marketing,authKeyId,auth,live,clock);
        var store=readScoped(() -> {
            var locator=permit.store();
            // 经办账号已离岗；不打开其身份，而从确切原草稿冻结来源定位原经纪号。
            var brokers=jdbc.query("""
                    SELECT o.broker_id FROM listing_signing_draft_day_store_origin o
                    JOIN listing_signing_draft d ON d.draft_id=o.draft_id AND d.actor_user_id=o.actor_user_id
                        AND d.broker_id=o.broker_id AND d.listing_id=o.listing_id AND d.listing_version=o.listing_version
                        AND d.request_id=o.command_id
                    WHERE o.actor_user_id=? AND o.company_id=? AND o.attributed_store_org_id=?
                        AND o.attributed_store_business_id=? AND o.attributed_mapping_version=? AND o.attributed_membership_id=?
                        AND o.business_date=?
                    ORDER BY o.draft_id LIMIT 65
                    """,(r,n)->r.getLong(1),caseScope.outgoing(),caseScope.company(),locator.organization(),locator.business(),
                    locator.mappingRevision(),locator.originMembership(),java.sql.Date.valueOf(locator.businessDate()));
            if (brokers.isEmpty() || brokers.size()>64 || brokers.get(0)<=0 || brokers.stream().distinct().count()!=1) return null;
            return new ListingHandoffSigningDraftFacts.StoreScope(caseScope.company(),locator.organization(),locator.business(),
                    caseScope.outgoing(),brokers.get(0));
        },(scope,snapshot) -> frozenStore(department,marketingKeyId,marketing,clock,scope,snapshot),null,false);
        if (!permit.store().matches(store)) throw unavailable();
        // 读前、读后分别对原案和授权发不同挑战，上一份活性结论不能替代后来变更。
        requireLive(permit,marketingKeyId,marketing,authKeyId,auth,live,clock);
        HandoffFinalizeCaseEvidence.verifyReadPermit(department,permit,authKeyId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueListing(department,store,keyId,signer);
    }

    private static void requireLive(HandoffFinalizeCaseEvidence.ReadPermit permit,String marketingId,java.security.PublicKey marketing,
            String authId,java.security.PublicKey auth,ReadLiveGate gate,java.time.Clock clock) {
        var challenge=java.util.UUID.randomUUID();
        final ReadCurrent confirmation;
        try { confirmation=gate.confirm(challenge); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        if (confirmation==null) throw unavailable();
        var now=clock.instant();
        HandoffFinalizeCaseEvidence.verifyLiveMarketing(permit,challenge,confirmation.marketing(),now,marketingId,marketing);
        HandoffFinalizeCaseEvidence.verifyLiveAuth(permit,challenge,confirmation.auth(),now,authId,auth);
    }

    private HandoffFinalizeCaseEvidence.Store frozenStore(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingKeyId,java.security.PublicKey marketing,java.time.Clock clock,ListingHandoffSigningDraftFacts.StoreScope scope,Snapshot snapshot) {
        var caseScope=department.scope();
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
            // 保留旧信封 threeKindsDigest 的三个类；本地同快照新份另列，不冒充旧信封已证明第四类。
            canonical.sort(String::compareTo);
            var store=new HandoffFinalizeCaseEvidence.Store(scope.storeOrgId(),scope.storeBusinessId(),
                    draft.attributedMappingVersion(),references.get(0),draft.businessDate().toString(),
                    AuthzCanonicalHash.bodyHash(String.join("\n",canonical).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingKeyId,marketing,clock.instant());
            return store;
    }

    @FunctionalInterface
    interface ReadLiveGate { ReadCurrent confirm(java.util.UUID challenge); }

    record ReadCurrent(HandoffFinalizeCaseEvidence.LiveCheck marketing,HandoffFinalizeCaseEvidence.LiveCheck auth) { }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    private <T> T readCurrent(java.util.function.BiFunction<ListingHandoffSigningDraftFacts.StoreScope,Snapshot,T> project,T unavailable,boolean includeFormal) {
        // 只接收已经验证的认证上下文；部门身份不能代替两个精确门店标识，别的经办也不能传入。
        AuthzRequestScope.requireOperation("listing.read");
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        Long storeOrg = AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY);
        Long store = AuthzRequestScope.businessIdentity("STORE");
        if (company == null || storeOrg == null || store == null) return unavailable;
        var scope = new ListingHandoffSigningDraftFacts.StoreScope(company, storeOrg, store, actor, broker);
        var result=readScoped(()->scope,project,unavailable,includeFormal);
        AuthzRequestScope.requireCurrent();
        return result;
    }

    private <T> T readScoped(java.util.function.Supplier<ListingHandoffSigningDraftFacts.StoreScope> identify,
            java.util.function.BiFunction<ListingHandoffSigningDraftFacts.StoreScope,Snapshot,T> project,T unavailable,boolean includeFormal) {
        try {
            var result = read.execute(status -> {
                // Connector/J 已在建事务时把 JDBC 只读传播到 MySQL；额外的 SET 会被只读连接拒绝。
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only", Boolean.class))) return unavailable;
                var scope=identify.get();
                if (scope==null || !scope.valid()) return unavailable;
                // 同一数据库、同一个受限事务快照；任何源不全都不返回部分明细。
                var draft = drafts.inspect(scope);
                if (draft.blocked()) return unavailable;
                var signing = signings.inspect(scope);
                if (signing.blocked()) return unavailable;
                var transfer = transfers.inspect(scope);
                if (transfer.blocked()) return unavailable;
                var pending=pendingSignings.inspect(scope);
                if (pending.blocked()) return unavailable;
                var appointments=includeFormal?formalAppointments.inspect(scope):null;
                if (appointments!=null && appointments.blocked()) return unavailable;
                return project.apply(scope,new Snapshot(false,draft.items(),signing.items(),transfer.items(),pending.items(),
                        appointments!=null,appointments==null?List.of():appointments.items()));
            });
            return result == null ? unavailable : result;
        } catch (DataAccessException | TransactionException failed) {
            // 超时、隔离冲突或数据库不可达只表示未证，不能冒充空盘点。
            return unavailable;
        }
    }

    private static Snapshot blocked() { return new Snapshot(true,List.of(),List.of(),List.of(),List.of(),false,List.of()); }

    record Snapshot(boolean blocked, List<ListingHandoffSigningDraftFacts.Item> drafts,
                    List<ListingHandoffReturnedSigningFacts.Item> returnedSignings,
                    List<ListingHandoffReturnedTransferFacts.Item> returnedTransfers,
                    List<ListingHandoffPendingSigningFacts.Item> pendingSignings,boolean formalAppointmentsChecked,
                    List<ListingHandoffFormalAppointmentFacts.Item> formalAppointments) { }
}
