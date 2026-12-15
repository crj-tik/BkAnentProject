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
        var store=readScoped(() -> departedAnchor(caseScope,permit.store()),(scope,snapshot) -> frozenStore(department,marketingKeyId,marketing,clock,scope,snapshot),null,false);
        if (!permit.store().matches(store)) throw unavailable();
        // 读前、读后分别对原案和授权发不同挑战，上一份活性结论不能替代后来变更。
        requireLive(permit,marketingKeyId,marketing,authKeyId,auth,live,clock);
        HandoffFinalizeCaseEvidence.verifyReadPermit(department,permit,authKeyId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueListing(department,store,keyId,signer);
    }

    private ListingHandoffSigningDraftFacts.StoreScope departedAnchor(HandoffFinalizeCaseEvidence.Case caseScope,
            HandoffFinalizeCaseEvidence.FrozenStore locator) {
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
    }

    HandoffFinalizeCaseEvidence.ListingAdditionalProof proveDepartedAdditionalCase(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,java.security.PublicKey auth,String keyId,
            java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingAdditionalReadPermit(department,permit,authId,auth,clock.instant());
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.ADDITIONAL);
        var observed=observeAdditional(department,marketingId,marketing,clock,scope,permit);
        if (observed==null) throw unavailable();
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.ADDITIONAL);
        // 读后再取独立本域快照；临界预约过期、被审核或材料换版都不能继续沿用。
        if (!observed.equals(observeAdditional(department,marketingId,marketing,clock,scope,permit))) throw unavailable();
        HandoffFinalizeCaseEvidence.verifyListingAdditionalReadPermit(department,permit,authId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueListingAdditionalProof(permit,observed.pending(),observed.formal(),keyId,signer);
    }

    HandoffFinalizeCaseEvidence.ListingFiveProof proveDepartedFiveCase(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,java.security.PublicKey marketing,HandoffFinalizeCaseEvidence.ReadPermit permit,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var sameCut=observeFive(department,marketingId,marketing,clock,scope,permit);
        if (sameCut==null) throw unavailable();
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        if (!sameCut.equals(observeFive(department,marketingId,marketing,clock,scope,permit))) throw unavailable();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueListingFiveProof(permit,sameCut,keyId,signer);
    }

    HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof proveDepartedPendingSigningItem(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest requested,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemRequest(permit,requested,marketingId,marketing);
        var exact=requested.selection();
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var latest=observeFive(department,marketingId,marketing,clock,scope,permit,exact);
        if (latest==null) throw unavailable();
        if (!latest.equals(exact.fiveCutDigest())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        // 双活后再取完整截点和确切项，待审、主位或材料漂移不能复用旧证。
        if (!latest.equals(observeFive(department,marketingId,marketing,clock,scope,permit,exact))) throw unavailable();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        var opaque=HandoffFinalizeCaseEvidence.listingPendingSigningOpaqueRef(department,exact.signingId(),keyId,signer);
        return HandoffFinalizeCaseEvidence.issueListingPendingSigningItemProof(requested,opaque,exact.versionDigest(),keyId,signer);
    }

    com.bkanent.common.authz.ListingDraftItemsEvidence.Proof proveDepartedSigningDraftItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        com.bkanent.common.authz.ListingDraftItemsEvidence.verifyRequest(permit,request,marketingId,marketing);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var observed=observeFiveDraftItems(department,marketingId,marketing,clock,scope,permit);
        if (observed==null) throw unavailable();
        if (!request.cutDigest().equals(observed.cut())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        if (!observed.equals(observeFiveDraftItems(department,marketingId,marketing,clock,scope,permit))) throw unavailable();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        // 名称/原编号/客户正文留在 Listing，接手侧只得到同案稳定匿名引用和不可变命令的独立版摘要。
        var rows=encodeDrafts(department,observed.drafts(),keyId,signer);
        return com.bkanent.common.authz.ListingDraftItemsEvidence.proof(request,rows,keyId,signer);
    }

    private DraftObservation observeFiveDraftItems(HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,
            java.security.PublicKey marketing,java.time.Clock clock,HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        return readScoped(()->departedAnchor(scope,permit.store()),(actor,snapshot)->{
            var anchor=frozenStore(department,marketingId,marketing,clock,actor,snapshot);
            if (!permit.store().matches(anchor) || !snapshot.formalAppointmentsChecked()
                    || snapshot.drafts().stream().anyMatch(d->d.operationDigest()==null || !d.operationDigest().matches("[a-f0-9]{64}")
                            || d.requestDigest()==null || !d.requestDigest().matches("[a-f0-9]{64}"))) return null;
            return new DraftObservation(fiveDigest(scope,snapshot),snapshot.drafts());
        },null,true,permit.store().mappingRevision(),true);
    }

    private record DraftObservation(String cut,java.util.List<ListingHandoffSigningDraftFacts.Item> drafts) { }

    com.bkanent.common.authz.ListingDraftItemsEvidence.Proof proveDepartedReturnedSigningItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedRequest(permit,request,marketingId,marketing);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var observed=observeFiveReturnedSignings(department,marketingId,marketing,clock,scope,permit);
        if (observed==null) throw unavailable();
        if (!request.cutDigest().equals(observed.cut())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        if (!observed.equals(observeFiveReturnedSignings(department,marketingId,marketing,clock,scope,permit))) throw unavailable();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        // 只把原主位的独立退回、退回版和被退材料摘要签入匿名版本，不给接手者原业务号或材料。
        var rows=encodeReturnedSignings(department,observed.items(),keyId,signer);
        return com.bkanent.common.authz.ListingDraftItemsEvidence.returnedProof(request,rows,keyId,signer);
    }

    private ReturnedSigningObservation observeFiveReturnedSignings(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,java.security.PublicKey marketing,java.time.Clock clock,HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        return readScoped(()->departedAnchor(scope,permit.store()),(actor,snapshot)->{
            var anchor=frozenStore(department,marketingId,marketing,clock,actor,snapshot);
            if (!permit.store().matches(anchor) || !snapshot.formalAppointmentsChecked()) return null;
            return new ReturnedSigningObservation(fiveDigest(scope,snapshot),snapshot.returnedSignings());
        },null,true,permit.store().mappingRevision(),true);
    }

    private record ReturnedSigningObservation(String cut,java.util.List<ListingHandoffReturnedSigningFacts.Item> items) { }

    com.bkanent.common.authz.ListingDraftItemsEvidence.Proof proveDepartedReturnedTransferItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedTransferRequest(permit,request,marketingId,marketing);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var observed=observeFiveReturnedTransfers(department,marketingId,marketing,clock,scope,permit);
        if (observed==null) throw unavailable();
        if (!request.cutDigest().equals(observed.cut())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        if (!observed.equals(observeFiveReturnedTransfers(department,marketingId,marketing,clock,scope,permit))) throw unavailable();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        // 只签同原店当前过户退回材料，不把仍有效的签约批准当作过户批准。
        var rows=encodeReturnedTransfers(department,observed.items(),keyId,signer);
        return com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferProof(request,rows,keyId,signer);
    }

    private ReturnedTransferObservation observeFiveReturnedTransfers(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,java.security.PublicKey marketing,java.time.Clock clock,HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        return readScoped(()->departedAnchor(scope,permit.store()),(actor,snapshot)->{
            var anchor=frozenStore(department,marketingId,marketing,clock,actor,snapshot);
            if (!permit.store().matches(anchor) || !snapshot.formalAppointmentsChecked()) return null;
            return new ReturnedTransferObservation(fiveDigest(scope,snapshot),snapshot.returnedTransfers());
        },null,true,permit.store().mappingRevision(),true);
    }

    private record ReturnedTransferObservation(String cut,java.util.List<ListingHandoffReturnedTransferFacts.Item> items) { }

    com.bkanent.common.authz.ListingDraftItemsEvidence.Proof proveDepartedFormalAppointmentItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFormalAppointmentRequest(permit,request,marketingId,marketing);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var observed=observeFiveFormalAppointments(department,marketingId,marketing,clock,scope,permit);
        if (observed==null) throw unavailable();
        if (!request.cutDigest().equals(observed.cut())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        if (!observed.equals(observeFiveFormalAppointments(department,marketingId,marketing,clock,scope,permit))) throw unavailable();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        // 整张短票不得跨越任何入证预约的计划时刻，且不在结果中披露具体时间。
        requireAppointmentPermitBeforeOccurrence(permit,observed.items());
        var rows=encodeFormalAppointments(department,observed.items(),keyId,signer);
        return com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentProof(request,rows,keyId,signer);
    }

    private FormalAppointmentObservation observeFiveFormalAppointments(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,java.security.PublicKey marketing,java.time.Clock clock,HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        return readScoped(()->departedAnchor(scope,permit.store()),(actor,snapshot)->{
            var anchor=frozenStore(department,marketingId,marketing,clock,actor,snapshot);
            if (!permit.store().matches(anchor) || !snapshot.formalAppointmentsChecked()) return null;
            return new FormalAppointmentObservation(fiveDigest(scope,snapshot),snapshot.formalAppointments());
        },null,true,permit.store().mappingRevision(),true);
    }

    private record FormalAppointmentObservation(String cut,java.util.List<ListingHandoffFormalAppointmentFacts.Item> items) { }

    static void requireAppointmentPermitBeforeOccurrence(HandoffFinalizeCaseEvidence.ReadPermit permit,
            java.util.List<ListingHandoffFormalAppointmentFacts.Item> appointments) {
        if (appointments.stream().anyMatch(item->item.plannedMs()<Math.multiplyExact(permit.expiresAt(),1000L))) {
            throw unavailable();
        }
    }

    HandoffFinalizeCaseEvidence.ListingFiveProof proveDepartedFiveEnumerationCut(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,java.security.PublicKey auth,String keyId,
            java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var first=observeFiveItems(scope,permit);
        if (first==null) throw unavailable();
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var latest=observeFiveItems(scope,permit);
        if (!first.equals(latest)) throw unavailable();
        requireAppointmentPermitBeforeOccurrence(permit,latest.formalAppointments());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueListingFiveProof(permit,fiveDigest(scope,latest),keyId,signer);
    }

    com.bkanent.common.authz.ListingDraftItemsEvidence.FiveItemsProof proveDepartedFiveItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFiveItemsRequest(permit,request,marketingId,marketing);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var first=observeFiveItems(scope,permit);
        if (first==null) throw unavailable();
        String snapshot=fiveDigest(scope,first);
        if (!snapshot.equals(request.cutDigest())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var latest=observeFiveItems(scope,permit);
        if (!first.equals(latest)) throw unavailable();
        requireAppointmentPermitBeforeOccurrence(permit,latest.formalAppointments());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        var signed=encodeFiveProof(department,request,snapshot,latest,keyId,signer);
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        return signed;
    }

    private static com.bkanent.common.authz.ListingDraftItemsEvidence.FiveItemsProof encodeFiveProof(
            HandoffFinalizeCaseEvidence.DepartmentProof department,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            String snapshot,Snapshot latest,String keyId,java.security.PrivateKey signer) {
        var pending=latest.pendingSignings().stream().map(x->{
            var exact=new HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection(x.signingId(),x.listingId(),x.holdId(),
                    x.registrationRevision(),x.listingVersion(),x.materialDigest(),x.businessDate().toString(),snapshot);
            return new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                    HandoffFinalizeCaseEvidence.listingPendingSigningOpaqueRef(department,x.signingId(),keyId,signer),exact.versionDigest());
        }).sorted(java.util.Comparator.comparing(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
        // 五类从同一 SERIALIZABLE 原生截点取项；不存在的类型仍明确签出空组。
        var groups=java.util.List.of(
                new com.bkanent.common.authz.ListingDraftItemsEvidence.Group(com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_KIND,pending),
                new com.bkanent.common.authz.ListingDraftItemsEvidence.Group(com.bkanent.common.authz.ListingDraftItemsEvidence.KIND,encodeDrafts(department,latest.drafts(),keyId,signer)),
                new com.bkanent.common.authz.ListingDraftItemsEvidence.Group(com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND,encodeReturnedSignings(department,latest.returnedSignings(),keyId,signer)),
                new com.bkanent.common.authz.ListingDraftItemsEvidence.Group(com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND,encodeReturnedTransfers(department,latest.returnedTransfers(),keyId,signer)),
                new com.bkanent.common.authz.ListingDraftItemsEvidence.Group(com.bkanent.common.authz.ListingDraftItemsEvidence.FORMAL_APPOINTMENT_KIND,encodeFormalAppointments(department,latest.formalAppointments(),keyId,signer)));
        return com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsProof(request,groups,keyId,signer);
    }

    com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle proveDepartedPendingTransferItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,java.security.PublicKey marketing,
            HandoffFinalizeCaseEvidence.ReadPermit permit,com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges challenges,
            String authId,java.security.PublicKey auth,String keyId,java.security.PrivateKey signer,ReadLiveGate live,
            java.time.Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || live==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        if (challenges==null) throw unavailable();
        var request=challenges.pending();
        com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFiveItemsRequest(permit,challenges.five(),marketingId,marketing);
        if (request==null) throw unavailable();
        boolean receiptPurpose=com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_RECEIPT_SOURCE.equals(request.kind());
        if (receiptPurpose) {
            com.bkanent.common.authz.ListingDraftItemsEvidence.verifyPendingTransferReceiptRequest(permit,request,marketingId,marketing);
        } else {
            com.bkanent.common.authz.ListingDraftItemsEvidence.verifyPendingTransferRequest(permit,request,marketingId,marketing);
        }
        if (!challenges.five().cutDigest().equals(request.cutDigest())
                || challenges.five().nonce().equals(request.nonce())) throw unavailable();
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var first=observePendingTransferItems(scope,permit,request.cutDigest());
        if (first==null) throw unavailable();
        requireLive(permit,marketingId,marketing,authId,auth,live,clock,ReadPurpose.FIVE);
        var latest=observePendingTransferItems(scope,permit,request.cutDigest());
        if (!first.equals(latest)) throw unavailable();
        requireAppointmentPermitBeforeOccurrence(permit,latest.five().formalAppointments());
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        // 只回同案匿名标识与版本；不把现待核材料放入原五类签名或签收协议。
        var items=latest.pending().stream().map(x->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferOpaque(department,x.submissionId(),keyId,signer),
                caseDigest("LISTING_CURRENT_PENDING_TRANSFER",new java.util.UUID(0,0),java.util.List.of(frame(
                        x.submissionId(),x.listingId(),x.signingId(),x.approvalId(),x.holdId(),x.signingRevision(),
                        x.evidenceRevision(),x.businessDate(),x.attributedMappingVersion(),x.correction(),x.materialDigest())))))
                .sorted(java.util.Comparator.comparing(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
        var signed=new com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle(
                HandoffFinalizeCaseEvidence.issueListingFiveProof(permit,request.cutDigest(),keyId,signer),
                encodeFiveProof(department,challenges.five(),request.cutDigest(),latest.five(),keyId,signer),
                receiptPurpose?com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferReceiptProof(request,items,keyId,signer)
                        :com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferProof(request,items,keyId,signer));
        // 即使两份脱敏账较大，返回前仍不得跨越原短时授权的终点。
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        return signed;
    }

    private PendingTransferObservation observePendingTransferItems(HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit,String expectedFiveCut) {
        return readScoped(()->departedEnumerationAnchor(scope,permit.store()),(actor,five)->{
            if (!five.formalAppointmentsChecked() || !fiveDigest(scope,five).equals(expectedFiveCut)) return null;
            var pending=transfers.inspectPending(actor,permit.store().mappingRevision());
            return pending.blocked()?null:new PendingTransferObservation(five,pending.items());
        },null,true,permit.store().mappingRevision(),true);
    }

    private record PendingTransferObservation(Snapshot five,List<ListingHandoffReturnedTransferFacts.PendingItem> pending) { }

    private Snapshot observeFiveItems(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.ReadPermit permit) {
        return readScoped(()->departedEnumerationAnchor(scope,permit.store()),(actor,snapshot)->
                snapshot.formalAppointmentsChecked()?snapshot:null,null,true,permit.store().mappingRevision(),true);
    }

    private ListingHandoffSigningDraftFacts.StoreScope departedEnumerationAnchor(HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.FrozenStore locator) {
        // 已提交草稿也可提供不可变历史业务锚，不能因此被归入当前未提交组。
        // Auth 双活先校实际原任职；Listing 再用 2330 保存的同人同店同映射、命令和摘要完整性锁定唯一原经纪。
        var sources=jdbc.query("""
                SELECT o.broker_id,o.receipt_digest,o.operation_digest,o.ingress_body_hash
                FROM listing_signing_draft_day_store_origin o
                JOIN listing_signing_draft d ON d.draft_id=o.draft_id AND d.actor_user_id=o.actor_user_id
                    AND d.broker_id=o.broker_id AND d.listing_id=o.listing_id AND d.listing_version=o.listing_version
                    AND d.request_id=o.command_id
                WHERE o.actor_user_id=? AND o.company_id=? AND o.attributed_store_org_id=?
                    AND o.attributed_store_business_id=? AND o.attributed_mapping_version=? AND o.attributed_membership_id=?
                    AND o.business_date=?
                ORDER BY o.draft_id LIMIT 65
                """,(r,n)->new EnumerationAnchor(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)),
                scope.outgoing(),scope.company(),locator.organization(),locator.business(),
                locator.mappingRevision(),locator.originMembership(),java.sql.Date.valueOf(locator.businessDate()));
        if (sources.isEmpty() || sources.size()>64 || sources.stream().anyMatch(value->!value.exact())
                || sources.stream().map(EnumerationAnchor::broker).distinct().count()!=1) return null;
        return new ListingHandoffSigningDraftFacts.StoreScope(scope.company(),locator.organization(),locator.business(),
                scope.outgoing(),sources.get(0).broker());
    }

    private record EnumerationAnchor(long broker,String receipt,String operation,String request) {
        boolean exact() { return broker>0 && hash(receipt) && hash(operation) && hash(request); }
        private static boolean hash(String value) { return value!=null && value.matches("[a-f0-9]{64}"); }
    }

    private static java.util.List<com.bkanent.common.authz.ListingDraftItemsEvidence.Item> encodeDrafts(
            HandoffFinalizeCaseEvidence.DepartmentProof department,java.util.List<ListingHandoffSigningDraftFacts.Item> items,
            String keyId,java.security.PrivateKey signer) {
        return items.stream().map(d->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                com.bkanent.common.authz.ListingDraftItemsEvidence.opaque(department,d.draftId(),keyId,signer),
                caseDigest("LISTING_UNSUBMITTED_SIGNING_DRAFT_2330",new java.util.UUID(0,0),java.util.List.of(
                        frame(d.draftId(),d.listingId(),d.listingVersion(),d.businessDate(),d.attributedMappingVersion(),
                                d.receiptDigest(),d.operationDigest(),d.requestDigest())))))
                .sorted(java.util.Comparator.comparing(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
    }

    private static java.util.List<com.bkanent.common.authz.ListingDraftItemsEvidence.Item> encodeReturnedSignings(
            HandoffFinalizeCaseEvidence.DepartmentProof department,java.util.List<ListingHandoffReturnedSigningFacts.Item> items,
            String keyId,java.security.PrivateKey signer) {
        return items.stream().map(x->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                com.bkanent.common.authz.ListingDraftItemsEvidence.returnedOpaque(department,x.returnId(),keyId,signer),
                caseDigest("LISTING_CURRENT_RETURNED_SIGNING",new java.util.UUID(0,0),java.util.List.of(
                        frame(x.signingId(),x.holdId(),x.listingId(),x.returnId(),x.returnRevision(),x.materialRevision(),
                                x.listingVersion(),x.digest(),x.returnDigest(),x.businessDate())))))
                .sorted(java.util.Comparator.comparing(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
    }

    private static java.util.List<com.bkanent.common.authz.ListingDraftItemsEvidence.Item> encodeReturnedTransfers(
            HandoffFinalizeCaseEvidence.DepartmentProof department,java.util.List<ListingHandoffReturnedTransferFacts.Item> items,
            String keyId,java.security.PrivateKey signer) {
        return items.stream().map(x->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferOpaque(department,x.returnId(),keyId,signer),
                caseDigest("LISTING_CURRENT_RETURNED_TRANSFER",new java.util.UUID(0,0),java.util.List.of(
                        frame(x.returnId(),x.submissionId(),x.listingId(),x.signingId(),x.approvalId(),x.holdId(),x.signingRevision(),
                                x.evidenceRevision(),x.businessDate(),x.attributedMappingVersion(),x.correction(),
                                x.materialDigest(),x.returnDigest())))))
                .sorted(java.util.Comparator.comparing(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
    }

    private static java.util.List<com.bkanent.common.authz.ListingDraftItemsEvidence.Item> encodeFormalAppointments(
            HandoffFinalizeCaseEvidence.DepartmentProof department,java.util.List<ListingHandoffFormalAppointmentFacts.Item> items,
            String keyId,java.security.PrivateKey signer) {
        return items.stream().map(x->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentOpaque(department,x.appointmentId(),keyId,signer),
                caseDigest("LISTING_FUTURE_FORMAL_APPOINTMENT",new java.util.UUID(0,0),java.util.List.of(
                        frame(x.appointmentId(),x.listingId(),x.listingVersion(),x.plannedMs(),x.businessDate(),x.commandDigest())))))
                .sorted(java.util.Comparator.comparing(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
    }

    private String observeFive(HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,
            java.security.PublicKey marketing,java.time.Clock clock,HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        return observeFive(department,marketingId,marketing,clock,scope,permit,null);
    }

    private String observeFive(HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,
            java.security.PublicKey marketing,java.time.Clock clock,HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection selected) {
        return readScoped(()->departedAnchor(scope,permit.store()),(actor,snapshot)->{
            var anchor=frozenStore(department,marketingId,marketing,clock,actor,snapshot);
            if (!permit.store().matches(anchor) || !snapshot.formalAppointmentsChecked()) return null;
            if (selected!=null && snapshot.pendingSignings().stream().filter(x->x.signingId().equals(selected.signingId())
                    && x.listingId()==selected.listingId() && x.holdId().equals(selected.holdId())
                    && x.registrationRevision()==selected.registrationRevision() && x.listingVersion()==selected.listingVersion()
                    && x.materialDigest().equals(selected.materialDigest()) && x.businessDate().toString().equals(selected.businessDate()))
                    .count()!=1) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return fiveDigest(scope,snapshot);
        },null,true,permit.store().mappingRevision(),true);
    }

    private static String fiveDigest(HandoffFinalizeCaseEvidence.Case scope,Snapshot snapshot) {
        // 五类来自同一个原生事务，旧版摘要定义保持不变。
            return caseDigest("LISTING_FIVE_ONE_NATIVE_CUT",scope.nonce(),java.util.stream.Stream.of(
                    snapshot.drafts().stream().map(x->frame("DRAFT",x.draftId(),x.listingId(),x.listingVersion(),x.businessDate(),
                            x.attributedMappingVersion(),x.receiptDigest())),
                    snapshot.returnedSignings().stream().map(x->frame("RETURNED_SIGNING",x.signingId(),x.listingId(),x.returnId(),
                            x.returnRevision(),x.materialRevision(),x.listingVersion(),x.digest(),x.returnDigest(),x.businessDate())),
                    snapshot.returnedTransfers().stream().map(x->frame("RETURNED_TRANSFER",x.returnId(),x.submissionId(),x.listingId(),
                            x.signingId(),x.signingRevision(),x.evidenceRevision(),x.businessDate(),x.materialDigest(),x.returnDigest())),
                    snapshot.pendingSignings().stream().map(x->frame("PENDING_SIGNING",x.signingId(),x.listingId(),x.holdId(),
                            x.registrationRevision(),x.listingVersion(),x.materialDigest(),x.businessDate())),
                    snapshot.formalAppointments().stream().map(x->frame("FUTURE_FORMAL_APPOINTMENT",x.appointmentId(),x.listingId(),
                            x.listingVersion(),x.plannedMs(),x.businessDate(),x.commandDigest())))
                    .flatMap(x->x).sorted().toList());
    }

    private Additional observeAdditional(HandoffFinalizeCaseEvidence.DepartmentProof department,String marketingId,
            java.security.PublicKey marketing,java.time.Clock clock,HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        return readScoped(()->departedAnchor(scope,permit.store()),(actor,snapshot)->{
            var frozen=frozenStore(department,marketingId,marketing,clock,actor,snapshot);
            if (!permit.store().matches(frozen) || !snapshot.formalAppointmentsChecked()) return null;
            var pending=snapshot.pendingSignings().stream().map(x->frame(x.signingId(),x.listingId(),x.holdId(),
                    x.registrationRevision(),x.listingVersion(),x.materialDigest(),x.businessDate())).sorted().toList();
            var formal=snapshot.formalAppointments().stream().map(x->frame(x.appointmentId(),x.listingId(),x.listingVersion(),
                    x.plannedMs(),x.businessDate(),x.commandDigest())).sorted().toList();
            return new Additional(caseDigest("PENDING_SIGNING",scope.nonce(),pending),
                    caseDigest("FUTURE_FORMAL_APPOINTMENT",scope.nonce(),formal));
        },null,true,permit.store().mappingRevision());
    }

    static String caseDigest(String domain,java.util.UUID nonce,List<String> items) {
        return AuthzCanonicalHash.bodyHash(frame(domain,nonce,String.join("",items)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static String frame(Object... fields) {
        var wire=new StringBuilder();
        for (var field:fields) {
            String value=field.toString();
            wire.append(value.length()).append(':').append(value);
        }
        return wire.toString();
    }

    private record Additional(String pending,String formal) { }

    private static void requireLive(HandoffFinalizeCaseEvidence.ReadPermit permit,String marketingId,java.security.PublicKey marketing,
            String authId,java.security.PublicKey auth,ReadLiveGate gate,java.time.Clock clock) {
        requireLive(permit,marketingId,marketing,authId,auth,gate,clock,ReadPurpose.BASE);
    }

    private static void requireLive(HandoffFinalizeCaseEvidence.ReadPermit permit,String marketingId,java.security.PublicKey marketing,
            String authId,java.security.PublicKey auth,ReadLiveGate gate,java.time.Clock clock,ReadPurpose purpose) {
        var challenge=java.util.UUID.randomUUID();
        final ReadCurrent confirmation;
        try { confirmation=gate.confirm(challenge); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        if (confirmation==null) throw unavailable();
        var now=clock.instant();
        if (purpose==ReadPurpose.FIVE) {
            HandoffFinalizeCaseEvidence.verifyListingFiveLiveMarketing(permit,challenge,confirmation.marketing(),now,marketingId,marketing);
            HandoffFinalizeCaseEvidence.verifyListingFiveLiveAuth(permit,challenge,confirmation.auth(),now,authId,auth);
        } else if (purpose==ReadPurpose.ADDITIONAL) {
            HandoffFinalizeCaseEvidence.verifyListingAdditionalLiveMarketing(permit,challenge,confirmation.marketing(),now,marketingId,marketing);
            HandoffFinalizeCaseEvidence.verifyListingAdditionalLiveAuth(permit,challenge,confirmation.auth(),now,authId,auth);
        } else {
            HandoffFinalizeCaseEvidence.verifyLiveMarketing(permit,challenge,confirmation.marketing(),now,marketingId,marketing);
            HandoffFinalizeCaseEvidence.verifyLiveAuth(permit,challenge,confirmation.auth(),now,authId,auth);
        }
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

    private enum ReadPurpose { BASE, ADDITIONAL, FIVE }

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
        return readScoped(identify,project,unavailable,includeFormal,0);
    }

    private <T> T readScoped(java.util.function.Supplier<ListingHandoffSigningDraftFacts.StoreScope> identify,
            java.util.function.BiFunction<ListingHandoffSigningDraftFacts.StoreScope,Snapshot,T> project,T unavailable,boolean includeFormal,
            long requiredAdditionalMapping) {
        return readScoped(identify,project,unavailable,includeFormal,requiredAdditionalMapping,false);
    }

    private <T> T readScoped(java.util.function.Supplier<ListingHandoffSigningDraftFacts.StoreScope> identify,
            java.util.function.BiFunction<ListingHandoffSigningDraftFacts.StoreScope,Snapshot,T> project,T unavailable,boolean includeFormal,
            long requiredAdditionalMapping,boolean sameCutFive) {
        try {
            var result = read.execute(status -> {
                // Connector/J 已在建事务时把 JDBC 只读传播到 MySQL；额外的 SET 会被只读连接拒绝。
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only", Boolean.class))) return unavailable;
                var scope=identify.get();
                if (scope==null || !scope.valid()) return unavailable;
                // 同一数据库、同一个受限事务快照；任何源不全都不返回部分明细。
                long baseMapping=sameCutFive?requiredAdditionalMapping:0;
                var draft = drafts.inspect(scope,baseMapping);
                if (draft.blocked()) return unavailable;
                var signing = signings.inspect(scope,baseMapping);
                if (signing.blocked()) return unavailable;
                var transfer = transfers.inspect(scope,baseMapping);
                if (transfer.blocked()) return unavailable;
                var pending=pendingSignings.inspect(scope,requiredAdditionalMapping);
                if (pending.blocked()) return unavailable;
                var appointments=includeFormal?formalAppointments.inspect(scope,requiredAdditionalMapping):null;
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
