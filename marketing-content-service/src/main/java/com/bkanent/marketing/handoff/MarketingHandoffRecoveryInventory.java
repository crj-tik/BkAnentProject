package com.bkanent.marketing.handoff;

import static com.bkanent.common.authz.MarketingHandoffOperations.READ_RECOVERY_SCOPE;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.RequestProof;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ResponseProof;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.Scope;
import com.bkanent.common.a2a.workflow.MarketingSaveLineage;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.draft.MarketingSaveLineageReader;
import com.bkanent.marketing.draft.MarketingReturnLineageReader;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.Ref;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 只读部分盘点。无 HTTP 或 RPC 注册，不写交接、接收或恢复状态，也不回填旧归属。 */
final class MarketingHandoffRecoveryInventory {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String marketingKeyId;
    private final PublicKey marketingKey;
    private final PrivateKey issuer;
    private final String sourceKeyId;
    private final PublicKey sourceKey;
    private final MarketingHandoffScope gate;
    private final MarketingHandoffJointArchive archive;
    private final TransactionTemplate reads;
    private final MarketingHandoffParticipantCut participantCut;

    MarketingHandoffRecoveryInventory(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, String marketingKeyId,
            PublicKey marketingKey, PrivateKey issuer, String sourceKeyId, PublicKey sourceKey) {
        this(jdbc,mapper,clock,marketingKeyId,marketingKey,issuer,sourceKeyId,sourceKey,null);
    }

    MarketingHandoffRecoveryInventory(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, String marketingKeyId,
            PublicKey marketingKey, PrivateKey issuer, String sourceKeyId, PublicKey sourceKey,MarketingHandoffParticipantCut participantCut) {
        this.participantCut=participantCut;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
        this.marketingKeyId = marketingKeyId;
        this.marketingKey = marketingKey;
        this.issuer = issuer;
        this.sourceKeyId = sourceKeyId;
        this.sourceKey = sourceKey;
        this.gate = new MarketingHandoffScope(new MarketingHandoffEvidenceLedger(jdbc, clock));
        this.archive = new MarketingHandoffJointArchive(jdbc, clock);
        reads = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        reads.setReadOnly(true);
    }

    MarketingHandoffIntegrity.Review inspectFinalize(long outgoing, Ref ref, BlockerSource agent) {
        var prior = finalizeScope(outgoing, ref);
        var ingress = AuthzRequestScope.requireCurrent();
        long now = clock.instant().getEpochSecond();
        long expires = Math.min(Math.min(now + 5, prior.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(), ingress.snapshot(), ingress.freshness()));
        if (expires <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var request = MarketingRecoveryInventoryProof.blockerRequest(new MarketingRecoveryInventoryProof.Request(
                prior.scope(), UUID.randomUUID(), now, expires), marketingKeyId, issuer);
        final MarketingRecoveryInventoryProof.BlockerProof reply;
        try {
            reply = agent.check(request);
        } catch (AuthzException denied) {
            throw denied;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if (reply == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (!prior.equals(finalizeScope(outgoing, ref))) throw conflict();
        if (MarketingRecoveryInventoryProof.verifyBlockerResponse(request, reply, sourceKeyId, sourceKey, clock.instant())) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        var result = new MarketingHandoffReceiptAudit(jdbc, clock).inspectBeforeFinalize(outgoing, ref);
        // Agent 无阻断不能让部分归档变全量；本地核验后再次确认同一案卷和证据未过期。
        if (!prior.equals(finalizeScope(outgoing, ref))) throw conflict();
        MarketingRecoveryInventoryProof.verifyBlockerResponse(request, reply, sourceKeyId, sourceKey, clock.instant());
        return result;
    }

    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.DepartmentProof issueDepartmentCase(long outgoing, Ref ref) {
        var verified = finalizeScope(outgoing, ref);
        var ingress = AuthzRequestScope.requireCurrent();
        long now = clock.instant().getEpochSecond();
        long until = Math.min(Math.min(now + 15, verified.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(), ingress.snapshot(), ingress.freshness()));
        if (until <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var scope = verified.scope();
        // 用不同用途签真实原 Department 案卷；旧 Agent blocker 不是办结或门店授权票。
        return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.issueDepartment(
                new com.bkanent.common.authz.HandoffFinalizeCaseEvidence.Case(scope.company(), scope.department(),
                        scope.outgoing(), scope.receiver(), scope.operator(), verified.assigner(), scope.assignment(),
                        scope.assignmentVersion(), scope.dutyVersion(), scope.cutVersion(), scope.cutDigest(),
                        UUID.randomUUID(), now, until),marketingKeyId,issuer);
    }

    void requireDepartmentCaseCurrent(long outgoing, Ref ref,
            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.DepartmentProof proof) {
        var signed = com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyDepartment(
                proof,marketingKeyId,marketingKey,clock.instant());
        var current = finalizeScope(outgoing, ref);
        var scope=current.scope();
        if (signed.company()!=scope.company() || signed.department()!=scope.department() || signed.outgoing()!=scope.outgoing()
                || signed.receiver()!=scope.receiver() || signed.reviewer()!=scope.operator() || signed.assigner()!=current.assigner()
                || !signed.assignment().equals(scope.assignment()) || signed.assignmentVersion()!=scope.assignmentVersion()
                || signed.dutyVersion()!=scope.dutyVersion() || signed.archiveVersion()!=scope.cutVersion()
                || !signed.cutDigest().equals(scope.cutDigest()) || signed.expiresAt()>current.until()) throw conflict();
    }

    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck recheckDepartedListingRead(long outgoing, Ref ref,
            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.DepartmentProof department,
            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit permit,UUID challenge,String authKeyId,PublicKey auth) {
        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyReadPermit(department,permit,authKeyId,auth,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestMarketingCurrent(permit,challenge,clock.instant(),marketingKeyId,issuer);
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckDepartedListingAdditionalRead(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,UUID challenge,
            String authId,PublicKey auth) {
        HandoffFinalizeCaseEvidence.verifyListingAdditionalReadPermit(department,permit,authId,auth,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return HandoffFinalizeCaseEvidence.attestListingAdditionalMarketingCurrent(permit,challenge,clock.instant(),marketingKeyId,issuer);
    }

    PartialBusinessEvidence inspectListingAdditionalEvidence(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingAdditionalProof proof,String authId,PublicKey auth,
            String listingId,PublicKey listing,SupplementalGrantCheck live) {
        if (auth==null || listing==null || live==null || auth.equals(listing) || auth.equals(marketingKey)
                || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var exact=HandoffFinalizeCaseEvidence.verifyListingAdditionalProof(department,permit,proof,
                authId,auth,listingId,listing,clock.instant());
        var challenge=UUID.randomUUID();
        var mark=recheckDepartedListingAdditionalRead(outgoing,ref,department,permit,challenge,authId,auth);
        final HandoffFinalizeCaseEvidence.LiveCheck checked;
        try { checked=live.confirm(challenge,mark); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var now=clock.instant();
        HandoffFinalizeCaseEvidence.verifyListingAdditionalReadPermit(department,permit,authId,auth,now);
        HandoffFinalizeCaseEvidence.verifyListingAdditionalLiveAuth(permit,challenge,checked,now,authId,auth);
        var digest=AuthzCanonicalHash.bodyHash((department.scope().nonce()+"\n"+exact.pendingSigningDigest()+"\n"
                +exact.formalAppointmentDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return new PartialBusinessEvidence("PARTIAL_LISTING_PENDING_SIGNING_AND_FORMAL_APPOINTMENT",digest);
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckDepartedListingFiveRead(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,UUID challenge,
            String authId,PublicKey auth) {
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return HandoffFinalizeCaseEvidence.attestListingFiveMarketingCurrent(permit,challenge,clock.instant(),marketingKeyId,issuer);
    }

    HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest selectPendingSigningEvidence(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,HandoffFinalizeCaseEvidence.ListingPendingSigningItemSelection selection,
            String authId,PublicKey auth,String listingId,PublicKey listing) {
        if (auth==null || listing==null || auth.equals(listing) || auth.equals(marketingKey) || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var current=HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,permit,five,authId,auth,listingId,listing,clock.instant());
        // 已受信的五类截点只限定候选范围，不能替代 Listing 域内真实的单项检测。
        if (selection==null || !current.sameSnapshotDigest().equals(selection.fiveCutDigest())) throw conflict();
        return HandoffFinalizeCaseEvidence.issueListingPendingSigningItemRequest(permit,selection,marketingKeyId,issuer);
    }

    PartialBusinessEvidence inspectListingFiveEvidence(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof proof,String authId,PublicKey auth,
            String listingId,PublicKey listing,SupplementalGrantCheck live) {
        if (auth==null || listing==null || live==null || auth.equals(listing) || auth.equals(marketingKey)
                || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var exact=HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,permit,proof,
                authId,auth,listingId,listing,clock.instant());
        var challenge=UUID.randomUUID();
        var mark=recheckDepartedListingFiveRead(outgoing,ref,department,permit,challenge,authId,auth);
        final HandoffFinalizeCaseEvidence.LiveCheck checked;
        try { checked=live.confirm(challenge,mark); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var now=clock.instant();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,now);
        HandoffFinalizeCaseEvidence.verifyListingFiveLiveAuth(permit,challenge,checked,now,authId,auth);
        var digest=AuthzCanonicalHash.bodyHash((department.scope().nonce()+"\n"+exact.sameSnapshotDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return new PartialBusinessEvidence("PARTIAL_LISTING_FIVE_ONE_NATIVE_SNAPSHOT",digest);
    }

    com.bkanent.common.authz.HandoffFinalizeCaseEvidence.LiveCheck recheckDepartedCustomerRead(long outgoing, Ref ref,
            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.DepartmentProof department,
            com.bkanent.common.authz.HandoffFinalizeCaseEvidence.ReadPermit permit,UUID challenge,String authKeyId,PublicKey auth) {
        com.bkanent.common.authz.HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authKeyId,auth,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return com.bkanent.common.authz.HandoffFinalizeCaseEvidence.attestCustomerMarketingCurrent(permit,challenge,clock.instant(),marketingKeyId,issuer);
    }

    HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest selectCustomerInquiryEvidence(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection selected,String authId,PublicKey auth) {
        if (auth==null || auth.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        // 选择只绑定已知原项，验源和活性仍由 Customer/AUTH 分别执行，不能签收或写案卷。
        return HandoffFinalizeCaseEvidence.issueCustomerInquiryItemRequest(permit,selected,marketingKeyId,issuer);
    }

    /** 只接受已有正本单项证，不探查咨询号，也不向归档追加签收项。 */
    SupplementalPreview previewCustomerSupplement(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest selected,HandoffFinalizeCaseEvidence.CustomerInquiryItemProof proof,
            String authId,PublicKey auth,String customerId,PublicKey customer,SupplementalGrantCheck live) {
        if (auth==null || customer==null || auth.equals(customer) || auth.equals(marketingKey)
                || customer.equals(marketingKey) || live==null) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var item=HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemProof(department,permit,selected,proof,
                authId,auth,marketingKeyId,marketingKey,customerId,customer,clock.instant());
        var challenge=UUID.randomUUID();
        var mark=recheckDepartedCustomerRead(outgoing,ref,department,permit,challenge,authId,auth);
        final HandoffFinalizeCaseEvidence.LiveCheck current;
        try { current=live.confirm(challenge,mark); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyCustomerLiveAuth(permit,challenge,current,clock.instant(),authId,auth);
        // 补充清单独立于原版；未证来源不得被单项正本转为已齐。
        var scope=department.scope();
        var version=customerSupplementVersion(scope,item.opaqueRef(),item.versionDigest());
        return new SupplementalPreview("PARTIAL",version,List.of(new SupplementalItem("CUSTOMER_OPEN_INQUIRY",
                item.opaqueRef(),item.versionDigest())));
    }

    static String customerSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,String opaque,String digest) {
        return AuthzCanonicalHash.bodyHash(("HANDOFF_CUSTOMER_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+opaque+"\n"+digest).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectCaseCustomerOpenInquiries(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,
            PublicKey auth,String customerId,PublicKey customer,CustomerEnumerationReader reader) {
        if (reader==null || auth==null || customer==null || auth.equals(customer) || auth.equals(marketingKey)
                || customer.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        var baseline=inspectReadableCaseSources(outgoing,ref,department);
        var first=readAllCustomerInquiryReceipts(department.scope());
        var request=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryRequest(permit,marketingKeyId,issuer);
        final HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof proved;
        try { proved=reader.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=inspectReadableCaseSources(outgoing,ref,department);
        var latest=readAllCustomerInquiryReceipts(department.scope());
        if (!first.equals(latest) || !baseline.equals(current)) throw conflict();
        var exact=HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryProof(department,permit,request,proved,
                authId,auth,marketingKeyId,marketingKey,customerId,customer,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var rows=new ArrayList<MarketingHandoffReceiptAudit.SourceItem>();
        var missing=new ArrayList<String>();
        for (var item:exact.items()) {
            String version=customerSupplementVersion(department.scope(),item.opaqueRef(),item.versionDigest());
            boolean received=latest.containsKey(new CustomerReceiptKey(item.opaqueRef(),item.versionDigest(),version));
            rows.add(new MarketingHandoffReceiptAudit.SourceItem(item.opaqueRef(),item.versionDigest(),received));
            if (!received) missing.add(item.opaqueRef());
        }
        var result=new ArrayList<>(current.sources());
        result.removeIf(row->"CUSTOMER_OPEN_INQUIRY".equals(row.source()));
        result.add(new MarketingHandoffReceiptAudit.SourceItems("CUSTOMER_OPEN_INQUIRY",rows.isEmpty()
                ?MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY:MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS,
                List.copyOf(rows),List.copyOf(missing)));
        // 仅开放咨询已确证；不存在全 Customer 或跨库全量凭证，也不动旧卷及签收。
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        return new MarketingHandoffReceiptAudit.SourceBoard(current.status(),List.copyOf(result));
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckMovedCustomerAssetRead(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            UUID challenge,String authId,PublicKey auth) {
        HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetReadPermit(department,permit,authId,auth,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return HandoffFinalizeCaseEvidence.attestMovedCustomerAssetMarketingCurrent(permit,challenge,clock.instant(),marketingKeyId,issuer);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectCaseCustomerOpenInquiryAssets(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,
            PublicKey auth,String customerId,PublicKey customer,CustomerEnumerationReader reader) {
        return inspectCaseCustomerOpenInquiryAssets(outgoing,ref,department,permit,authId,auth,customerId,customer,reader,false);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectMovedCaseCustomerOpenInquiryAssets(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,
            PublicKey auth,String customerId,PublicKey customer,CustomerEnumerationReader reader) {
        return inspectCaseCustomerOpenInquiryAssets(outgoing,ref,department,permit,authId,auth,customerId,customer,reader,true);
    }

    private MarketingHandoffReceiptAudit.SourceBoard inspectCaseCustomerOpenInquiryAssets(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,
            PublicKey auth,String customerId,PublicKey customer,CustomerEnumerationReader reader,boolean moved) {
        if (reader==null || auth==null || customer==null || auth.equals(customer) || auth.equals(marketingKey)
                || customer.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        if (moved) HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetReadPermit(department,permit,authId,auth,clock.instant());
        else HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        var baseline=inspectReadableCaseSources(outgoing,ref,department);
        var request=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryAssetRequest(permit,marketingKeyId,issuer);
        final HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof proved;
        try { proved=reader.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=inspectReadableCaseSources(outgoing,ref,department);
        if (!baseline.equals(current)) throw conflict();
        var exact=HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryAssetProof(department,permit,request,proved,
                authId,auth,marketingKeyId,marketingKey,customerId,customer,clock.instant(),moved);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        // 只接既有内部调店核验得出的原资产正项；不把离职或其他授权票转换成接手清单。
        if (moved && participantCut!=null) participantCut.bindVerified(department.scope(),permit,exact.items());
        var items=exact.items().stream().map(i->new MarketingHandoffReceiptAudit.SourceItem(i.opaqueRef(),i.versionDigest(),false)).toList();
        var result=new ArrayList<>(current.sources());
        String source="CUSTOMER_OPEN_INQUIRY_ORIGINAL_ASSET";
        result.removeIf(row->source.equals(row.source()));
        // 独立来源行只表明原资产店正项；不消费旧归因的收讫、不证明 Customer 全量或正式生效。
        result.add(new MarketingHandoffReceiptAudit.SourceItems(source,MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,
                items,items.stream().map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList()));
        return new MarketingHandoffReceiptAudit.SourceBoard(current.status(),List.copyOf(result));
    }

    private java.util.Map<CustomerReceiptKey,UUID> readAllCustomerInquiryReceipts(HandoffFinalizeCaseEvidence.Case scope) {
        try {
            return Objects.requireNonNull(reads.execute(tx->{
                var rows=jdbc.query("""
                        SELECT item_ref,item_version,supplement_version,receipt_ref
                        FROM marketing_handoff_customer_supplement_receipt
                        WHERE company_id=? AND department_id=? AND outgoing_id=? AND receiver_id=?
                          AND assignment_ref=? AND assignment_version=? AND duty_version=? AND archive_version=? AND cut_digest=?
                        ORDER BY item_ref,item_version,supplement_version LIMIT 65
                        """,(rs,n)->java.util.Map.entry(new CustomerReceiptKey(rs.getString(1),rs.getString(2),rs.getString(3)),
                        UUID.fromString(rs.getString(4))),scope.company(),scope.department(),scope.outgoing(),scope.receiver(),
                        scope.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),scope.archiveVersion(),scope.cutDigest());
                if (rows.size()>64) throw unavailable();
                var values=new java.util.HashMap<CustomerReceiptKey,UUID>();
                for (var row:rows) if (values.putIfAbsent(row.getKey(),row.getValue())!=null) throw conflict();
                return java.util.Map.copyOf(values);
            }));
        } catch (DataAccessException | TransactionException | IllegalArgumentException failed) {
            throw unavailable();
        }
    }

    private record CustomerReceiptKey(String ref,String version,String supplement) { }

    @FunctionalInterface interface CustomerEnumerationReader {
        HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof read(HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest request);
    }

    /** 只核当前源项的独立补充账；不把旧簿或一项收讫算成完整交接。 */
    SupplementalReceiptReview reviewCustomerSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest selected,HandoffFinalizeCaseEvidence.CustomerInquiryItemProof proof,
            String authId,PublicKey auth,String customerId,PublicKey customer,SupplementalGrantCheck live,
            SupplementalItemReader customerSource) {
        if (customerSource==null || auth==null || customer==null || auth.equals(customer)
                || auth.equals(marketingKey) || customer.equals(marketingKey) || live==null) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var priorItem=HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemProof(department,permit,selected,proof,
                authId,auth,marketingKeyId,marketingKey,customerId,customer,clock.instant());
        // 只用原已受签的选择重读，必须由 Customer 回签新的 nonce，不能回放签收时的证。
        var refreshedSelection=HandoffFinalizeCaseEvidence.issueCustomerInquiryItemRequest(permit,selected.selection(),marketingKeyId,issuer);
        final HandoffFinalizeCaseEvidence.CustomerInquiryItemProof currentItem;
        try { currentItem=customerSource.read(refreshedSelection); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=previewCustomerSupplement(outgoing,ref,department,permit,refreshedSelection,currentItem,authId,auth,customerId,customer,live);
        var nowItem=current.items().get(0);
        if (!priorItem.opaqueRef().equals(nowItem.opaqueRef()) || !priorItem.versionDigest().equals(nowItem.versionDigest())) throw conflict();
        var prior=readSupplementalReceipt(department.scope(),current);
        // 第二次活挑战和独立快照同时排除读账期间的改派、撤权、新旧版混用或新增回执。
        var refreshed=previewCustomerSupplement(outgoing,ref,department,permit,refreshedSelection,currentItem,authId,auth,customerId,customer,live);
        var observed=readSupplementalReceipt(department.scope(),refreshed);
        if (!current.equals(refreshed) || !prior.equals(observed)) throw conflict();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return new SupplementalReceiptReview("PARTIAL",current.version(),current.items().get(0),
                observed.isEmpty() ? "NOT_RECEIVED" : "RECEIVED");
    }

    private List<UUID> readSupplementalReceipt(HandoffFinalizeCaseEvidence.Case scope,SupplementalPreview current) {
        var item=current.items().get(0);
        try {
            var refs=Objects.requireNonNull(reads.execute(tx->jdbc.query("""
                    SELECT receipt_ref FROM marketing_handoff_customer_supplement_receipt
                    WHERE company_id=? AND department_id=? AND outgoing_id=? AND receiver_id=?
                      AND assignment_ref=? AND assignment_version=? AND duty_version=? AND archive_version=? AND cut_digest=?
                      AND supplement_version=? AND item_ref=? AND item_version=?
                    """,(rs,n)->UUID.fromString(rs.getString(1)),scope.company(),scope.department(),scope.outgoing(),scope.receiver(),
                    scope.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),scope.archiveVersion(),scope.cutDigest(),
                    current.version(),item.opaqueRef(),item.versionDigest())));
            if (refs.size()>1) throw unavailable();
            return refs;
        } catch (DataAccessException | TransactionException | IllegalArgumentException failed) {
            throw unavailable();
        }
    }

    @FunctionalInterface interface SupplementalItemReader {
        HandoffFinalizeCaseEvidence.CustomerInquiryItemProof read(HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest request);
    }

    record SupplementalReceiptReview(String coverage,String version,SupplementalItem item,String receiptState) { }

    // 以接手命令的一次性挑战绑定审核；只读 FINALIZE 或旧工作许可都不能单独签发。
    SupplementalReceiptAuthority authorizeCustomerSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest selected,HandoffFinalizeCaseEvidence.CustomerInquiryItemProof proof,
            String authId,PublicKey auth,String customerId,PublicKey customer,SupplementalGrantCheck live,UUID attempt) {
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        if (attempt==null) throw conflict();
        var preview=previewCustomerSupplement(outgoing,ref,department,permit,selected,proof,authId,auth,customerId,customer,live);
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return new SupplementalReceiptAuthority(department.scope(),preview.version(),preview.items().get(0),
                attempt,permit.expiresAt());
    }

    SupplementalReceiptAuthority authorizeListingPendingSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest selected,
            HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof original,String authId,PublicKey auth,
            String listingId,PublicKey listing,ListingPendingItemReader source,SupplementalGrantCheck live,UUID attempt) {
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        if (attempt==null || source==null || live==null || auth==null || listing==null || auth.equals(listing)
                || auth.equals(marketingKey) || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var prior=HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemProof(department,permit,selected,original,
                authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        var fresh=selectPendingSigningEvidence(outgoing,ref,department,permit,five,selected.selection(),authId,auth,listingId,listing);
        // 针对本次收讫挑战另取原生单项证；旧签名、预览或客户端选择都不能作为写入授权。
        final HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof proof;
        final HandoffFinalizeCaseEvidence.LiveCheck check;
        try {
            proof=source.read(fresh);
            var mark=recheckDepartedListingFiveRead(outgoing,ref,department,permit,attempt,authId,auth);
            check=live.confirm(attempt,mark);
        } catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemProof(department,permit,fresh,proof,
                authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        if (!prior.opaqueRef().equals(current.opaqueRef()) || !prior.versionDigest().equals(current.versionDigest())) throw conflict();
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyListingFiveLiveAuth(permit,attempt,check,clock.instant(),authId,auth);
        var item=new SupplementalItem(MarketingHandoffSupplementalReceipt.LISTING_PENDING_KIND,current.opaqueRef(),current.versionDigest());
        return new SupplementalReceiptAuthority(department.scope(),listingPendingSupplementVersion(department.scope(),item),
                item,attempt,permit.expiresAt());
    }

    SupplementalReceiptAuthority authorizeListingDraftSupplement(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,com.bkanent.common.authz.ListingDraftItemsEvidence.Request selected,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof original,String opaqueRef,
            String authId,PublicKey auth,String listingId,PublicKey listing,DraftItemsReader source,SupplementalGrantCheck live,UUID attempt) {
        return authorizeListingCaseSupplement(outgoing,ref,department,permit,five,selected,original,opaqueRef,authId,auth,
                listingId,listing,source,live,attempt,ListingReceiptSource.DRAFT);
    }

    SupplementalReceiptAuthority authorizeListingReturnedSupplement(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,com.bkanent.common.authz.ListingDraftItemsEvidence.Request selected,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof original,String opaqueRef,
            String authId,PublicKey auth,String listingId,PublicKey listing,DraftItemsReader source,SupplementalGrantCheck live,UUID attempt) {
        return authorizeListingCaseSupplement(outgoing,ref,department,permit,five,selected,original,opaqueRef,authId,auth,
                listingId,listing,source,live,attempt,ListingReceiptSource.RETURNED_SIGNING);
    }

    SupplementalReceiptAuthority authorizeListingReturnedTransferSupplement(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,com.bkanent.common.authz.ListingDraftItemsEvidence.Request selected,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof original,String opaqueRef,
            String authId,PublicKey auth,String listingId,PublicKey listing,DraftItemsReader source,SupplementalGrantCheck live,UUID attempt) {
        return authorizeListingCaseSupplement(outgoing,ref,department,permit,five,selected,original,opaqueRef,authId,auth,
                listingId,listing,source,live,attempt,ListingReceiptSource.RETURNED_TRANSFER);
    }

    SupplementalReceiptAuthority authorizeListingFormalAppointmentSupplement(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,com.bkanent.common.authz.ListingDraftItemsEvidence.Request selected,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof original,String opaqueRef,
            String authId,PublicKey auth,String listingId,PublicKey listing,DraftItemsReader source,SupplementalGrantCheck live,UUID attempt) {
        return authorizeListingCaseSupplement(outgoing,ref,department,permit,five,selected,original,opaqueRef,authId,auth,
                listingId,listing,source,live,attempt,ListingReceiptSource.FORMAL_APPOINTMENT);
    }

    private SupplementalReceiptAuthority authorizeListingCaseSupplement(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,com.bkanent.common.authz.ListingDraftItemsEvidence.Request selected,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof original,String opaqueRef,
            String authId,PublicKey auth,String listingId,PublicKey listing,DraftItemsReader source,SupplementalGrantCheck live,UUID attempt,ListingReceiptSource receiptSource) {
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        if (attempt==null || source==null || live==null || auth==null || listing==null || auth.equals(listing)
                || auth.equals(marketingKey) || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var prior=verifyListingReceiptItems(department,permit,five,selected,original,authId,auth,listingId,listing,receiptSource);
        var originalItem=prior.items().stream().filter(item->item.opaqueRef().equals(opaqueRef)).findFirst()
                .orElseThrow(MarketingHandoffRecoveryInventory::conflict);
        var fresh=switch (receiptSource) {
            case DRAFT -> com.bkanent.common.authz.ListingDraftItemsEvidence.request(permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
            case RETURNED_SIGNING -> com.bkanent.common.authz.ListingDraftItemsEvidence.returnedRequest(
                    permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
            case RETURNED_TRANSFER -> com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferRequest(
                    permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
            case FORMAL_APPOINTMENT -> com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentRequest(
                    permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
        };
        final com.bkanent.common.authz.ListingDraftItemsEvidence.Proof signature;
        final HandoffFinalizeCaseEvidence.LiveCheck check;
        try {
            signature=source.read(fresh);
            var mark=recheckDepartedListingFiveRead(outgoing,ref,department,permit,attempt,authId,auth);
            check=live.confirm(attempt,mark);
        } catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=verifyListingReceiptItems(department,permit,five,fresh,signature,authId,auth,listingId,listing,receiptSource);
        // 本次原生双活结果必须仍含确切原状态与材料版；不能用旧退回/草稿换作收讫。
        if (!current.items().contains(originalItem)) throw conflict();
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyListingFiveLiveAuth(permit,attempt,check,clock.instant(),authId,auth);
        var item=new SupplementalItem(receiptSource.kind,originalItem.opaqueRef(),originalItem.versionDigest());
        var version=switch (receiptSource) {
            case DRAFT -> listingDraftSupplementVersion(department.scope(),item);
            case RETURNED_SIGNING -> listingReturnedSupplementVersion(department.scope(),item);
            case RETURNED_TRANSFER -> listingReturnedTransferSupplementVersion(department.scope(),item);
            case FORMAL_APPOINTMENT -> listingFormalAppointmentSupplementVersion(department.scope(),item);
        };
        return new SupplementalReceiptAuthority(department.scope(),version,item,attempt,permit.expiresAt());
    }

    private com.bkanent.common.authz.ListingDraftItemsEvidence.Proof verifyListingReceiptItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof proof,String authId,PublicKey auth,String listingId,PublicKey listing,
            boolean returned) {
        return verifyListingReceiptItems(department,permit,five,request,proof,authId,auth,listingId,listing,
                returned?ListingReceiptSource.RETURNED_SIGNING:ListingReceiptSource.DRAFT);
    }

    private com.bkanent.common.authz.ListingDraftItemsEvidence.Proof verifyListingReceiptItems(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,com.bkanent.common.authz.ListingDraftItemsEvidence.Request request,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof proof,String authId,PublicKey auth,String listingId,PublicKey listing,
            ListingReceiptSource type) {
        return switch (type) {
            case DRAFT -> com.bkanent.common.authz.ListingDraftItemsEvidence.verifyProof(department,permit,five,request,proof,
                    authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
            case RETURNED_SIGNING -> com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedProof(department,permit,five,request,proof,
                    authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
            case RETURNED_TRANSFER -> com.bkanent.common.authz.ListingDraftItemsEvidence.verifyReturnedTransferProof(department,permit,five,request,proof,
                    authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
            case FORMAL_APPOINTMENT -> com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFormalAppointmentProof(department,permit,five,request,proof,
                    authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        };
    }

    private enum ListingReceiptSource {
        DRAFT(com.bkanent.common.authz.ListingDraftItemsEvidence.KIND),
        RETURNED_SIGNING(com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND),
        FORMAL_APPOINTMENT(com.bkanent.common.authz.ListingDraftItemsEvidence.FORMAL_APPOINTMENT_KIND),
        RETURNED_TRANSFER(com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND);
        private final String kind;
        ListingReceiptSource(String kind) { this.kind=kind; }
    }

    SupplementalReceiptAuthority authorizeListingPendingTransferSupplement(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof previouslyObserved,String opaqueRef,String itemVersion,UUID attempt,
            String authId,PublicKey auth,String listingId,PublicKey listing,ListingPendingTransferReader source,
            SupplementalGrantCheck live) {
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        if (source==null || live==null || previouslyObserved==null || attempt==null || auth==null || listing==null
                || auth.equals(listing) || auth.equals(marketingKey) || listing.equals(marketingKey)) throw unavailable();
        if (opaqueRef==null || itemVersion==null || !opaqueRef.matches("[a-f0-9]{64}")
                || !itemVersion.matches("[a-f0-9]{64}")) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        String cut=previouslyObserved.sameSnapshotDigest();
        var five=com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsRequest(permit,cut,marketingKeyId,issuer);
        var selected=com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferReceiptRequest(permit,cut,attempt,
                marketingKeyId,issuer);
        final com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle current;
        final HandoffFinalizeCaseEvidence.LiveCheck check;
        try {
            current=source.read(new com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges(five,selected));
            var mark=recheckDepartedListingFiveRead(outgoing,ref,department,permit,attempt,authId,auth);
            check=live.confirm(attempt,mark);
        } catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        if (current==null || current.cut()==null
                || Objects.equals(previouslyObserved.permitHash(),current.cut().permitHash())) throw conflict();
        com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFiveItemsProof(department,permit,current.cut(),five,current.five(),
                authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        var proof=com.bkanent.common.authz.ListingDraftItemsEvidence.verifyPendingTransferReceiptProof(department,permit,current.cut(),
                selected,current.pending(),authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        // 前端或早前清单只提供待核的匿名引用；必须由绑定本次收讫挑战的 Listing 现版原证重新确认。
        if (!proof.items().contains(new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(opaqueRef,itemVersion))) throw conflict();
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyListingFiveLiveAuth(permit,attempt,check,clock.instant(),authId,auth);
        var item=new SupplementalItem(com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_KIND,opaqueRef,itemVersion);
        return new SupplementalReceiptAuthority(department.scope(),listingPendingTransferSupplementVersion(department.scope(),item),
                item,attempt,permit.expiresAt());
    }

    static String listingPendingTransferSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,SupplementalItem item) {
        return AuthzCanonicalHash.bodyHash(("HANDOFF_LISTING_PENDING_TRANSFER_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+item.opaqueRef()+"\n"+item.versionDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    static String listingReturnedTransferSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,SupplementalItem item) {
        return AuthzCanonicalHash.bodyHash(("HANDOFF_LISTING_RETURNED_TRANSFER_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+item.opaqueRef()+"\n"+item.versionDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    static String listingFormalAppointmentSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,SupplementalItem item) {
        return AuthzCanonicalHash.bodyHash(("HANDOFF_LISTING_FORMAL_APPOINTMENT_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+item.opaqueRef()+"\n"+item.versionDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    static String listingReturnedSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,SupplementalItem item) {
        return AuthzCanonicalHash.bodyHash(("HANDOFF_LISTING_RETURNED_SIGNING_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+item.opaqueRef()+"\n"+item.versionDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    static String listingDraftSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,SupplementalItem item) {
        return AuthzCanonicalHash.bodyHash(("HANDOFF_LISTING_UNSUBMITTED_DRAFT_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+item.opaqueRef()+"\n"+item.versionDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    @FunctionalInterface interface DraftItemsReader {
        com.bkanent.common.authz.ListingDraftItemsEvidence.Proof read(com.bkanent.common.authz.ListingDraftItemsEvidence.Request request);
    }

    /** 独立终审仅实时核这一个原待审项的 Listing 附属收讫。 */
    SupplementalReceiptReview reviewListingPendingSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest selected,
            HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof original,String authId,PublicKey auth,
            String listingId,PublicKey listing,ListingPendingItemReader source,SupplementalGrantCheck live) {
        if (source==null || live==null || auth==null || listing==null || auth.equals(listing)
                || auth.equals(marketingKey) || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var prior=HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemProof(department,permit,selected,original,
                authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        var fresh=selectPendingSigningEvidence(outgoing,ref,department,permit,five,selected.selection(),authId,auth,listingId,listing);
        final HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof proof;
        try { proof=source.read(fresh); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemProof(department,permit,fresh,proof,
                authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        if (!prior.opaqueRef().equals(current.opaqueRef()) || !prior.versionDigest().equals(current.versionDigest())) throw conflict();
        var item=new SupplementalItem(MarketingHandoffSupplementalReceipt.LISTING_PENDING_KIND,
                current.opaqueRef(),current.versionDigest());
        var version=listingPendingSupplementVersion(department.scope(),item);
        // 原生来源重新核证后，两次独立活性与账本快照均须匹配本案同指定人、现值守和确切类型。
        confirmListingItemReview(outgoing,ref,department,permit,authId,auth,live);
        var first=readListingTypedReceipt(department.scope(),version,item);
        confirmListingItemReview(outgoing,ref,department,permit,authId,auth,live);
        var second=readListingTypedReceipt(department.scope(),version,item);
        if (!first.equals(second)) throw conflict();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemProof(department,permit,fresh,proof,
                authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        return new SupplementalReceiptReview("PARTIAL",version,item,second.isEmpty()?"NOT_RECEIVED":"RECEIVED");
    }

    SupplementalReceiptReview reviewListingDraftSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingDraftBoardInput input) {
        return reviewListingCaseItem(outgoing,ref,department,authId,auth,input,ListingReceiptSource.DRAFT);
    }

    SupplementalReceiptReview reviewListingReturnedSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingDraftBoardInput input) {
        return reviewListingCaseItem(outgoing,ref,department,authId,auth,input,ListingReceiptSource.RETURNED_SIGNING);
    }

    SupplementalReceiptReview reviewListingReturnedTransferSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingDraftBoardInput input) {
        return reviewListingCaseItem(outgoing,ref,department,authId,auth,input,ListingReceiptSource.RETURNED_TRANSFER);
    }

    SupplementalReceiptReview reviewListingFormalAppointmentSupplementReceipt(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingDraftBoardInput input) {
        return reviewListingCaseItem(outgoing,ref,department,authId,auth,input,ListingReceiptSource.FORMAL_APPOINTMENT);
    }

    private SupplementalReceiptReview reviewListingCaseItem(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingDraftBoardInput input,ListingReceiptSource kind) {
        if (input==null || input.source()==null || input.live()==null || auth==null || input.sourceKey()==null
                || auth.equals(input.sourceKey()) || auth.equals(marketingKey) || marketingKey.equals(input.sourceKey())) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var permit=input.permit();
        var five=input.five();
        var prior=verifyListingReceiptItems(department,permit,five,input.selected(),input.original(),authId,auth,
                input.sourceKeyId(),input.sourceKey(),kind);
        var item=prior.items().stream().filter(row->row.opaqueRef().equals(input.opaqueRef())).findFirst()
                .orElseThrow(MarketingHandoffRecoveryInventory::conflict);
        var fresh=switch(kind) {
            case DRAFT -> com.bkanent.common.authz.ListingDraftItemsEvidence.request(permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
            case RETURNED_SIGNING -> com.bkanent.common.authz.ListingDraftItemsEvidence.returnedRequest(permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
            case RETURNED_TRANSFER -> com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferRequest(permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
            case FORMAL_APPOINTMENT -> com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentRequest(permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
        };
        final com.bkanent.common.authz.ListingDraftItemsEvidence.Proof recent;
        try { recent=input.source().read(fresh); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=verifyListingReceiptItems(department,permit,five,fresh,recent,authId,auth,input.sourceKeyId(),input.sourceKey(),kind);
        // 已提交、重提或换材料版时不得凭历史收讫把事务认成当前事项。
        if (!current.items().contains(item)) throw conflict();
        var typed=new SupplementalItem(prior.kind(),item.opaqueRef(),item.versionDigest());
        var version=switch(kind) {
            case DRAFT -> listingDraftSupplementVersion(department.scope(),typed);
            case RETURNED_SIGNING -> listingReturnedSupplementVersion(department.scope(),typed);
            case RETURNED_TRANSFER -> listingReturnedTransferSupplementVersion(department.scope(),typed);
            case FORMAL_APPOINTMENT -> listingFormalAppointmentSupplementVersion(department.scope(),typed);
        };
        confirmListingItemReview(outgoing,ref,department,permit,authId,auth,input.live());
        var first=readListingTypedReceipt(department.scope(),version,typed);
        confirmListingItemReview(outgoing,ref,department,permit,authId,auth,input.live());
        var second=readListingTypedReceipt(department.scope(),version,typed);
        if (!first.equals(second)) throw conflict();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        verifyListingReceiptItems(department,permit,five,fresh,recent,authId,auth,input.sourceKeyId(),input.sourceKey(),kind);
        return new SupplementalReceiptReview("PARTIAL",version,typed,second.isEmpty()?"NOT_RECEIVED":"RECEIVED");
    }

    private void confirmListingItemReview(long outgoing,Ref ref,HandoffFinalizeCaseEvidence.DepartmentProof department,
            HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,PublicKey auth,SupplementalGrantCheck live) {
        var challenge=UUID.randomUUID();
        var mark=recheckDepartedListingFiveRead(outgoing,ref,department,permit,challenge,authId,auth);
        final HandoffFinalizeCaseEvidence.LiveCheck check;
        try { check=live.confirm(challenge,mark); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        HandoffFinalizeCaseEvidence.verifyListingFiveLiveAuth(permit,challenge,check,clock.instant(),authId,auth);
        requireDepartmentCaseCurrent(outgoing,ref,department);
    }

    private List<UUID> readListingTypedReceipt(HandoffFinalizeCaseEvidence.Case scope,String version,SupplementalItem item) {
        try {
            var refs=Objects.requireNonNull(reads.execute(tx->jdbc.query("""
                    SELECT receipt_ref FROM marketing_handoff_listing_supplement_receipt
                    WHERE company_id=? AND department_id=? AND outgoing_id=? AND receiver_id=? AND item_kind=?
                      AND assignment_ref=? AND assignment_version=? AND duty_version=? AND archive_version=? AND cut_digest=?
                      AND supplement_version=? AND item_ref=? AND item_version=?
                    """,(rs,n)->UUID.fromString(rs.getString(1)),scope.company(),scope.department(),scope.outgoing(),scope.receiver(),
                    item.kind(),scope.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),scope.archiveVersion(),
                    scope.cutDigest(),version,item.opaqueRef(),item.versionDigest())));
            if (refs.size()>1) throw unavailable();
            return refs;
        } catch (DataAccessException | TransactionException | IllegalArgumentException failed) {
            throw unavailable();
        }
    }

    static String listingPendingSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,SupplementalItem item) {
        // 案卷版与本项版参与幂等；短票或活性挑战更新不改变同版原回执。
        return AuthzCanonicalHash.bodyHash(("HANDOFF_LISTING_PENDING_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+item.opaqueRef()+"\n"+item.versionDigest()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    @FunctionalInterface interface ListingPendingItemReader {
        HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof read(HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest request);
    }

    /** 内部一次性能力不能由客户端的预览字段构造，且不携带 Customer 原咨询号。 */
    static final class SupplementalReceiptAuthority {
        final HandoffFinalizeCaseEvidence.Case scope;
        final String version;
        final SupplementalItem item;
        final UUID challenge;
        final long expiresAt;
        final Runnable sourceRecheck;
        private SupplementalReceiptAuthority(HandoffFinalizeCaseEvidence.Case scope,String version,SupplementalItem item,
                UUID challenge,long expiresAt) {
            this(scope,version,item,challenge,expiresAt,()->{});
        }
        private SupplementalReceiptAuthority(HandoffFinalizeCaseEvidence.Case scope,String version,SupplementalItem item,
                UUID challenge,long expiresAt,Runnable sourceRecheck) {
            this.scope=scope;
            this.version=version;
            this.item=item;
            this.challenge=challenge;
            this.expiresAt=expiresAt;
            this.sourceRecheck=sourceRecheck;
        }
    }

    @FunctionalInterface interface SupplementalGrantCheck {
        HandoffFinalizeCaseEvidence.LiveCheck confirm(UUID challenge,HandoffFinalizeCaseEvidence.LiveCheck marketing);
    }
    record SupplementalPreview(String coverage,String version,List<SupplementalItem> items) { }
    record SupplementalItem(String kind,String opaqueRef,String versionDigest) { }

    /** 同案双域只读校验；不写正式办结、不声称四/五项或任何业务全集。 */
    PartialBusinessEvidence inspectBusinessEvidence(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,
            HandoffFinalizeCaseEvidence.ReadPermit listingPermit,HandoffFinalizeCaseEvidence.ListingProof listing,
            HandoffFinalizeCaseEvidence.ReadPermit customerPermit,HandoffFinalizeCaseEvidence.CustomerInquiryProof customer,
            BusinessTrust trust,BusinessGrantCheck live) {
        if (trust==null || live==null || !trust.distinctFrom(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var before=clock.instant();
        HandoffFinalizeCaseEvidence.verifyReadPermit(department,listingPermit,trust.authId(),trust.auth(),before);
        var store=HandoffFinalizeCaseEvidence.verifyListing(department,listing,trust.listingId(),trust.listing());
        var customerDigest=HandoffFinalizeCaseEvidence.verifyCustomerInquiryProof(department,customerPermit,customer,
                trust.authId(),trust.auth(),trust.customerId(),trust.customer(),before);
        if (!listingPermit.store().matches(store) || !customerPermit.store().equals(listingPermit.store())
                || !listingPermit.grantId().equals(customerPermit.grantId())
                || listingPermit.grantVersion()!=customerPermit.grantVersion()
                || listingPermit.permissionRevision()!=customerPermit.permissionRevision()
                || listingPermit.nonce().equals(customerPermit.nonce())) throw conflict();
        // 两种不同许可分别以新的挑战复核授权；任何一个被撤、过期或重新指派都不留部分成功。
        var a=UUID.randomUUID();
        var b=UUID.randomUUID();
        var lm=recheckDepartedListingRead(outgoing,ref,department,listingPermit,a,trust.authId(),trust.auth());
        var cm=recheckDepartedCustomerRead(outgoing,ref,department,customerPermit,b,trust.authId(),trust.auth());
        final BusinessLive reply;
        try { reply=live.confirm(a,lm,b,cm); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        if (reply==null) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var after=clock.instant();
        HandoffFinalizeCaseEvidence.verifyLiveAuth(listingPermit,a,reply.listing(),after,trust.authId(),trust.auth());
        HandoffFinalizeCaseEvidence.verifyCustomerLiveAuth(customerPermit,b,reply.customer(),after,trust.authId(),trust.auth());
        var digest=AuthzCanonicalHash.bodyHash((department.scope().nonce()+"\n"+department.scope().cutDigest()+"\n"
                +store.threeKindsDigest()+"\n"+customerDigest).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return new PartialBusinessEvidence("PARTIAL_LISTING_THREE_AND_CUSTOMER_INQUIRY",digest);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectReadableCaseSources(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department) {
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var rows=new MarketingHandoffReceiptAudit(jdbc,clock).inspectCaseSources(outgoing,ref,
                (purpose,value)->sourceBoardOpaque(department.scope(),purpose,value));
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return rows;
    }

    private String sourceBoardOpaque(HandoffFinalizeCaseEvidence.Case base,String purpose,String value) {
        var salt=base.company()+":"+base.department()+":"+base.outgoing()+":"+base.receiver()+":"
                +base.assignment()+":"+base.assignmentVersion()+":"+base.dutyVersion()+":"+base.archiveVersion()+":"+base.cutDigest();
        return AuthzCanonicalHash.bodyHash(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                "bkanent:marketing:handoff-source-board-opaque:v1",com.bkanent.common.authz.AuthzContract.ALGORITHM,
                (purpose+"\n"+salt+"\n"+value).getBytes(java.nio.charset.StandardCharsets.UTF_8),issuer));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectReadableCaseSourcesWithListingPending(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest selected,
            HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof original,String authId,PublicKey auth,
            String listingId,PublicKey listing,ListingPendingItemReader source,SupplementalGrantCheck live) {
        return inspectCaseSourceSupplements(outgoing,ref,department,authId,auth,
                new ListingBoardInput(permit,five,selected,original,listingId,listing,source,live),null);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectCaseSourceSupplements(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingBoardInput listing,CustomerBoardInput customer) {
        return inspectUnifiedCaseSourceBoard(outgoing,ref,department,authId,auth,listing,customer,null);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedCaseSourceBoard(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingBoardInput listing,CustomerBoardInput customer,AgentBoardSource agent) {
        return inspectUnifiedCaseSourceBoard(outgoing,ref,department,authId,auth,listing,customer,agent,null);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedCaseSourceBoard(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingBoardInput listing,
            CustomerBoardInput customer,AgentBoardSource agent,ListingDraftBoardInput draft) {
        return inspectUnifiedCaseSourceBoard(outgoing,ref,department,authId,auth,listing,customer,agent,draft,null);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedCaseSourceBoard(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingBoardInput listing,
            CustomerBoardInput customer,AgentBoardSource agent,ListingDraftBoardInput draft,ListingDraftBoardInput returned) {
        return inspectUnifiedCaseSourceBoard(outgoing,ref,department,authId,auth,listing,customer,agent,draft,returned,null);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedCaseSourceBoard(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingBoardInput listing,
            CustomerBoardInput customer,AgentBoardSource agent,ListingDraftBoardInput draft,ListingDraftBoardInput returned,
            ListingDraftBoardInput transfer) {
        return inspectUnifiedCaseSourceBoard(outgoing,ref,department,authId,auth,listing,customer,agent,draft,returned,transfer,null);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedCaseSourceBoard(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,ListingBoardInput listing,
            CustomerBoardInput customer,AgentBoardSource agent,ListingDraftBoardInput draft,ListingDraftBoardInput returned,
            ListingDraftBoardInput transfer,ListingDraftBoardInput appointment) {
        // 本次活证只可由同案 Listing 信任源签发，不能用其它域或旧回执替代。
        if (appointment!=null && ((listing!=null && !Objects.equals(appointment.sourceKey(),listing.sourceKey()))
                || (draft!=null && !Objects.equals(appointment.sourceKey(),draft.sourceKey()))
                || (returned!=null && !Objects.equals(appointment.sourceKey(),returned.sourceKey()))
                || (transfer!=null && !Objects.equals(appointment.sourceKey(),transfer.sourceKey()))
                || (customer!=null && Objects.equals(appointment.sourceKey(),customer.sourceKey()))
                || (agent!=null && Objects.equals(appointment.sourceKey(),sourceKey)))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        // 过户退回只接受本案同一 Listing 信任源，不复用其他域的验签身份。
        if (transfer!=null && ((listing!=null && !Objects.equals(transfer.sourceKey(),listing.sourceKey()))
                || (draft!=null && !Objects.equals(transfer.sourceKey(),draft.sourceKey()))
                || (returned!=null && !Objects.equals(transfer.sourceKey(),returned.sourceKey()))
                || (customer!=null && Objects.equals(transfer.sourceKey(),customer.sourceKey()))
                || (agent!=null && Objects.equals(transfer.sourceKey(),sourceKey)))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (returned!=null && ((listing!=null && !Objects.equals(returned.sourceKey(),listing.sourceKey()))
                || (draft!=null && !Objects.equals(returned.sourceKey(),draft.sourceKey()))
                || (customer!=null && Objects.equals(returned.sourceKey(),customer.sourceKey()))
                || (agent!=null && Objects.equals(returned.sourceKey(),sourceKey)))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (draft!=null && ((listing!=null && !Objects.equals(draft.sourceKey(),listing.sourceKey()))
                || (customer!=null && Objects.equals(draft.sourceKey(),customer.sourceKey()))
                || (agent!=null && Objects.equals(draft.sourceKey(),sourceKey)))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if ((listing!=null && customer!=null && Objects.equals(listing.sourceKey(),customer.sourceKey()))
                || (agent!=null && (sourceKey.equals(marketingKey) || sourceKey.equals(auth)
                    || listing!=null && sourceKey.equals(listing.sourceKey()) || customer!=null && sourceKey.equals(customer.sourceKey())))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (agent!=null) AuthzRequestScope.requireOperation(READ_RECOVERY_SCOPE);
        var initial=inspectReadableCaseSources(outgoing,ref,department);
        var listingItem=listing==null?null:reviewListingPendingSupplementReceipt(outgoing,ref,department,
                listing.permit(),listing.five(),listing.selected(),listing.original(),authId,auth,
                listing.sourceKeyId(),listing.sourceKey(),listing.source(),listing.live());
        var customerItem=customer==null?null:reviewCustomerSupplementReceipt(outgoing,ref,department,
                customer.permit(),customer.selected(),customer.original(),authId,auth,customer.sourceKeyId(),
                customer.sourceKey(),customer.live(),customer.source());
        var draftItem=draft==null?null:reviewListingDraftSupplementReceipt(outgoing,ref,department,authId,auth,draft);
        var returnedItem=returned==null?null:reviewListingReturnedSupplementReceipt(outgoing,ref,department,authId,auth,returned);
        var transferItem=transfer==null?null:reviewListingReturnedTransferSupplementReceipt(outgoing,ref,department,authId,auth,transfer);
        var appointmentItem=appointment==null?null:reviewListingFormalAppointmentSupplementReceipt(outgoing,ref,department,authId,auth,appointment);
        var verifiedAgent=agent==null?null:observeAgentCaseSource(outgoing,ref,department,agent,initial);
        var current=inspectReadableCaseSources(outgoing,ref,department);
        if (!initial.equals(current)) throw conflict();
        var now=clock.instant();
        var sources=new ArrayList<>(current.sources());
        if (listingItem!=null) {
            HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,listing.permit(),authId,auth,now);
            sources.add(supplementBoardRow(listingItem,"LISTING_PENDING_SIGNING"));
        }
        if (customerItem!=null) {
            HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,customer.permit(),authId,auth,now);
            sources.add(supplementBoardRow(customerItem,"CUSTOMER_OPEN_INQUIRY"));
        }
        if (draftItem!=null) {
            HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,draft.permit(),authId,auth,now);
            sources.add(supplementBoardRow(draftItem,com.bkanent.common.authz.ListingDraftItemsEvidence.KIND));
        }
        if (returnedItem!=null) {
            HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,returned.permit(),authId,auth,now);
            sources.add(supplementBoardRow(returnedItem,com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND));
        }
        if (transferItem!=null) {
            HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,transfer.permit(),authId,auth,now);
            sources.add(supplementBoardRow(transferItem,com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND));
        }
        if (appointmentItem!=null) {
            HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,appointment.permit(),authId,auth,now);
            sources.add(supplementBoardRow(appointmentItem,com.bkanent.common.authz.ListingDraftItemsEvidence.FORMAL_APPOINTMENT_KIND));
        }
        if (verifiedAgent!=null) {
            MarketingRecoveryInventoryProof.verifyResponse(verifiedAgent.request(),verifiedAgent.response(),sourceKeyId,sourceKey,now);
            if (!verifiedAgent.scope().equals(finalizeScope(outgoing,ref))) throw conflict();
            // 仅替换同名 Agent 未证行，绝不覆盖别域的确切事项或缺签。
            sources.removeIf(row->"AGENT_RECOVERY".equals(row.source()));
            sources.add(verifiedAgent.row());
        }
        requireDepartmentCaseCurrent(outgoing,ref,department);
        // 双次本地检查、各域分别活核，不是跨库共同截点、全量证明或办结授权。
        return new MarketingHandoffReceiptAudit.SourceBoard(current.status(),List.copyOf(sources));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedEnumeratedCaseSources(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingEnumerationBoardInput listing,CustomerBoardInput customer,AgentBoardSource agent) {
        if (listing==null) return inspectUnifiedCaseSourceBoard(outgoing,ref,department,authId,auth,null,customer,agent);
        if (customer!=null && Objects.equals(listing.key(),customer.sourceKey())
                || agent!=null && Objects.equals(listing.key(),sourceKey)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        boolean hasOtherProvider=customer!=null || agent!=null;
        var baseline=hasOtherProvider?inspectReadableCaseSources(outgoing,ref,department):null;
        var listingBoard=listing.pendingTransfer()==null
                ?inspectCaseListingFiveItems(outgoing,ref,department,listing.permit(),listing.cut(),
                    authId,auth,listing.keyId(),listing.key(),listing.read())
                :inspectCaseListingPendingTransfers(outgoing,ref,department,listing.permit(),listing.cut(),
                    authId,auth,listing.keyId(),listing.key(),listing.pendingTransfer());
        // Listing 子流程已经在独立授权前后两读同一基础清单，不另接其它源时不重复读并耗尽短票。
        if (!hasOtherProvider) return listingBoard;
        var composite=inspectUnifiedCaseSourceBoard(outgoing,ref,department,authId,auth,null,customer,agent);
        if (!baseline.equals(inspectReadableCaseSources(outgoing,ref,department))) throw conflict();
        var result=new ArrayList<>(composite.sources());
        for (var row:listingBoard.sources()) {
            if (!LISTING_ENUMERATED_KINDS.contains(row.source())
                    && !(listing.pendingTransfer()!=null
                        && com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_KIND.equals(row.source()))) continue;
            result.removeIf(old->old.source().equals(row.source()));
            result.add(row);
        }
        // 默认只替换原五类；新待审过户必须有独立签名，其他业务域与未知继续保留。
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,listing.permit(),authId,auth,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return new MarketingHandoffReceiptAudit.SourceBoard(composite.status(),List.copyOf(result));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedEnumeratedBusinessSources(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingEnumerationBoardInput listing,CustomerEnumerationBoardInput customer,AgentBoardSource agent) {
        return inspectUnifiedEnumeratedBusinessSources(outgoing,ref,department,authId,auth,listing,customer,agent,false);
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedEnumeratedBusinessSources(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingEnumerationBoardInput listing,CustomerEnumerationBoardInput customer,AgentBoardSource agent,boolean originalCustomerAsset) {
        if (originalCustomerAsset && customer==null) throw unavailable();
        if (customer==null) return inspectUnifiedEnumeratedCaseSources(outgoing,ref,department,authId,auth,listing,null,agent);
        if (listing!=null && Objects.equals(customer.key(),listing.key())
                || agent!=null && Objects.equals(customer.key(),sourceKey)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var baseline=inspectReadableCaseSources(outgoing,ref,department);
        var customerBoard=originalCustomerAsset
                ?inspectCaseCustomerOpenInquiryAssets(outgoing,ref,department,customer.permit(),authId,auth,customer.keyId(),customer.key(),customer.read())
                :inspectCaseCustomerOpenInquiries(outgoing,ref,department,customer.permit(),authId,auth,customer.keyId(),customer.key(),customer.read());
        var composite=inspectUnifiedEnumeratedCaseSources(outgoing,ref,department,authId,auth,listing,null,agent);
        if (!baseline.equals(inspectReadableCaseSources(outgoing,ref,department))) throw conflict();
        var customerGroupId=originalCustomerAsset?"CUSTOMER_OPEN_INQUIRY_ORIGINAL_ASSET":"CUSTOMER_OPEN_INQUIRY";
        var customerGroup=customerBoard.sources().stream().filter(row->customerGroupId.equals(row.source())).findFirst()
                .orElseThrow(MarketingHandoffRecoveryInventory::conflict);
        var result=new ArrayList<>(composite.sources());
        result.removeIf(row->row.source().equals(customerGroup.source()));
        result.add(customerGroup);
        if (listing!=null) HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,listing.permit(),authId,auth,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,customer.permit(),authId,auth,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        // 两域证据各自新鲜，只扩准确的来源类别，仍不宣称跨库统一截点或完整交接。
        return new MarketingHandoffReceiptAudit.SourceBoard(composite.status(),List.copyOf(result));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedEnumeratedBusinessSources(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingEnumerationBoardInput listing,CustomerEnumerationBoardInput customer,AgentBoardSource agent,
            AgentLiveReviewSource reviewSource) {
        if (reviewSource==null) return inspectUnifiedEnumeratedBusinessSources(outgoing,ref,department,authId,auth,listing,customer,agent);
        if (listing!=null && sourceKey.equals(listing.key()) || customer!=null && sourceKey.equals(customer.key())
                || sourceKey.equals(marketingKey) || sourceKey.equals(auth)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var before=inspectReadableCaseSources(outgoing,ref,department);
        var scoped=finalizeScope(outgoing,ref);
        var ingress=AuthzRequestScope.requireCurrent();
        long now=clock.instant().getEpochSecond();
        long until=Math.min(Math.min(now+MarketingRecoveryInventoryProof.MAX_SECONDS,scoped.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        if (until<=now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        AuthzRequestScope.requireOperation(READ_RECOVERY_SCOPE);
        var request=MarketingRecoveryInventoryProof.reviewInventoryRequest(new MarketingRecoveryInventoryProof.Request(
                scoped.scope(),UUID.randomUUID(),now,until),marketingKeyId,issuer);
        final MarketingRecoveryInventoryProof.ReviewInventoryProof signed;
        try { signed=reviewSource.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var composite=inspectUnifiedEnumeratedBusinessSources(outgoing,ref,department,authId,auth,listing,customer,agent);
        if (!scoped.equals(finalizeScope(outgoing,ref)) || !before.equals(inspectReadableCaseSources(outgoing,ref,department))) throw conflict();
        var checked=MarketingRecoveryInventoryProof.verifyReviewInventoryResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        var state=switch(checked.coverage()) {
            case UNPROVEN -> MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN;
            case PROVEN_EMPTY -> MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY;
            case EXACT_ITEMS -> MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS;
        };
        var items=checked.items().stream().map(row->new MarketingHandoffReceiptAudit.SourceItem(
                row.opaqueRef(),row.versionDigest(),false)).toList();
        var result=new ArrayList<>(composite.sources());
        // 只替换可证明的待审动作类别，保留 SAVE/退回/续办/发布等其它恢复不全；不把同稿多个业务动作强制去重。
        result.removeIf(row->"AGENT_ORIGINAL_PENDING_REVIEW".equals(row.source()));
        result.add(new MarketingHandoffReceiptAudit.SourceItems("AGENT_ORIGINAL_PENDING_REVIEW",state,items,
                items.stream().map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList()));
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return new MarketingHandoffReceiptAudit.SourceBoard(composite.status(),List.copyOf(result));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedWithAgentInFlight(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingEnumerationBoardInput listing,CustomerEnumerationBoardInput customer,
            AgentBoardSource privateLegacy,AgentLiveReviewSource review,AgentInFlightSource inFlight) {
        if (inFlight==null) return inspectUnifiedEnumeratedBusinessSources(outgoing,ref,department,authId,auth,listing,customer,privateLegacy,review);
        if (privateLegacy==null || sourceKey.equals(marketingKey) || sourceKey.equals(auth)
                || listing!=null && sourceKey.equals(listing.key()) || customer!=null && sourceKey.equals(customer.key())) throw unavailable();
        AuthzRequestScope.requireOperation(READ_RECOVERY_SCOPE);
        var current=finalizeScope(outgoing,ref);
        var initial=inspectReadableCaseSources(outgoing,ref,department);
        var ingress=AuthzRequestScope.requireCurrent();
        long at=clock.instant().getEpochSecond();
        long end=Math.min(Math.min(at+MarketingRecoveryInventoryProof.MAX_SECONDS,current.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        if (end<=at) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var originalRequest=new MarketingRecoveryInventoryProof.Request(current.scope(),UUID.randomUUID(),at,end);
        var request=MarketingRecoveryInventoryProof.inFlightRequest(originalRequest,marketingKeyId,issuer);
        final MarketingRecoveryInventoryProof.InFlightProof signed;
        try { signed=inFlight.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var exact=MarketingRecoveryInventoryProof.verifyInFlightResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        // 旧受限 lineage 只在原授权服务内部验真实营销原回执；新外形不增加任何原请求字段。
        var legacy=observeAgentCaseSource(outgoing,ref,department,privateLegacy,initial);
        var composite=inspectUnifiedEnumeratedBusinessSources(outgoing,ref,department,authId,auth,listing,customer,null,review);
        if (!initial.equals(inspectReadableCaseSources(outgoing,ref,department)) || !current.equals(finalizeScope(outgoing,ref))
                || !current.equals(legacy.scope())) throw conflict();
        MarketingRecoveryInventoryProof.verifyInFlightResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        var oldProof=MarketingRecoveryInventoryProof.verifyResponse(legacy.request(),legacy.response(),sourceKeyId,sourceKey,clock.instant());
        var reconcile=matchOriginalInFlight(originalRequest,exact,oldProof,legacy);
        var rows=new ArrayList<>(composite.sources());
        rows.removeIf(row->"AGENT_RECOVERY".equals(row.source()) || "AGENT_ORIGINAL_IN_FLIGHT".equals(row.source()));
        // 避免既有部分旧行和已确证全枚举的同工作显示两次；其它 Agent 活动仍未证。
        rows.add(reconcile.complete()?new MarketingHandoffReceiptAudit.SourceItems("AGENT_RECOVERY",
                MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,List.of(),List.of()):legacy.row());
        rows.add(reconcile.row());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return new MarketingHandoffReceiptAudit.SourceBoard(composite.status(),List.copyOf(rows));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedWithOriginalPrepare(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingEnumerationBoardInput listing,CustomerEnumerationBoardInput customer,
            AgentBoardSource privateLegacy,AgentLiveReviewSource review,AgentInFlightSource inFlight,AgentPrepareSource prepare) {
        if (prepare==null) return inspectUnifiedWithAgentInFlight(outgoing,ref,department,authId,auth,listing,customer,
                privateLegacy,review,inFlight);
        if (sourceKey.equals(marketingKey) || sourceKey.equals(auth)
                || listing!=null && sourceKey.equals(listing.key()) || customer!=null && sourceKey.equals(customer.key())) throw unavailable();
        AuthzRequestScope.requireOperation(READ_RECOVERY_SCOPE);
        var current=finalizeScope(outgoing,ref);
        var initial=inspectReadableCaseSources(outgoing,ref,department);
        var ingress=AuthzRequestScope.requireCurrent();
        long at=clock.instant().getEpochSecond();
        long end=Math.min(Math.min(at+MarketingRecoveryInventoryProof.MAX_SECONDS,current.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        if (end<=at) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var original=new MarketingRecoveryInventoryProof.Request(current.scope(),UUID.randomUUID(),at,end);
        var request=MarketingRecoveryInventoryProof.prepareInventoryRequest(original,marketingKeyId,issuer);
        var before=readPrepare(original);
        final MarketingRecoveryInventoryProof.PrepareProof signed;
        try { signed=prepare.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        MarketingRecoveryInventoryProof.verifyPrepareInventoryResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        var composite=inspectUnifiedWithAgentInFlight(outgoing,ref,department,authId,auth,listing,customer,
                privateLegacy,review,inFlight);
        var after=readPrepare(original);
        if (!initial.equals(inspectReadableCaseSources(outgoing,ref,department)) || !current.equals(finalizeScope(outgoing,ref))) throw conflict();
        MarketingRecoveryInventoryProof.verifyPrepareInventoryResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        var rows=new ArrayList<>(composite.sources());
        rows.removeIf(row->"AGENT_PUBLICATION_PREPARE_WAIT".equals(row.source()));
        var match=MarketingPrepareInventory.reconcile(original,before,after,signed);
        var receipts=reads.execute(tx->prepareReceipts(department.scope(),match));
        if (!receipts.equals(reads.execute(tx->prepareReceipts(department.scope(),match)))) throw conflict();
        if (!Objects.equals(after,readPrepare(original))) throw conflict();
        MarketingRecoveryInventoryProof.verifyPrepareInventoryResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        rows.add(receipts);
        rows.add(new MarketingHandoffReceiptAudit.SourceItems("AGENT_PUBLICATION_EXECUTION_AND_RESUME",
                MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,List.of(),List.of()));
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return new MarketingHandoffReceiptAudit.SourceBoard(composite.status(),List.copyOf(rows));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectUnifiedWithOriginalClicks(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,String authId,PublicKey auth,
            ListingEnumerationBoardInput listing,CustomerEnumerationBoardInput customer,
            AgentBoardSource privateLegacy,AgentLiveReviewSource review,AgentInFlightSource inFlight,AgentPrepareSource prepare,AgentClickSource clicks) {
        if (clicks==null) return inspectUnifiedWithOriginalPrepare(outgoing,ref,department,authId,auth,listing,customer,
                privateLegacy,review,inFlight,prepare);
        if (sourceKey.equals(marketingKey) || sourceKey.equals(auth)
                || listing!=null && sourceKey.equals(listing.key()) || customer!=null && sourceKey.equals(customer.key())) throw unavailable();
        AuthzRequestScope.requireOperation(READ_RECOVERY_SCOPE);
        var current=finalizeScope(outgoing,ref);
        var initial=inspectReadableCaseSources(outgoing,ref,department);
        var ingress=AuthzRequestScope.requireCurrent();
        long at=clock.instant().getEpochSecond();
        long end=Math.min(Math.min(at+MarketingRecoveryInventoryProof.MAX_SECONDS,current.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        if (end<=at) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var original=new MarketingRecoveryInventoryProof.Request(current.scope(),UUID.randomUUID(),at,end);
        var request=MarketingRecoveryInventoryProof.clickInventoryRequest(original,marketingKeyId,issuer);
        var before=readClick(original);
        var audit=new MarketingHandoffReceiptAudit(jdbc,clock);
        var externalBefore=audit.exactExternalUnknownForDedup(outgoing,ref,(purpose,material)->sourceBoardOpaque(department.scope(),purpose,material));
        final MarketingRecoveryInventoryProof.ClickProof signed;
        try { signed=clicks.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        MarketingRecoveryInventoryProof.verifyClickInventoryResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        var composite=inspectUnifiedWithOriginalPrepare(outgoing,ref,department,authId,auth,listing,customer,
                privateLegacy,review,inFlight,prepare);
        var after=readClick(original);
        var externalAfter=audit.exactExternalUnknownForDedup(outgoing,ref,(purpose,material)->sourceBoardOpaque(department.scope(),purpose,material));
        if (!externalBefore.equals(externalAfter)) throw conflict();
        if (!initial.equals(inspectReadableCaseSources(outgoing,ref,department)) || !current.equals(finalizeScope(outgoing,ref))) throw conflict();
        MarketingRecoveryInventoryProof.verifyClickInventoryResponse(request,signed,sourceKeyId,sourceKey,clock.instant());
        var rows=new ArrayList<>(composite.sources());
        rows.addAll(MarketingClickInventory.withoutExternalDuplicates(original,after,signed,
                MarketingClickInventory.reconcile(original,before,after,signed),externalAfter));
        // 入队物理证据、非人工恢复及历史站外，从未被这两个子类代替。
        rows.add(new MarketingHandoffReceiptAudit.SourceItems("AGENT_PUBLICATION_BROKER_AND_RESUME",
                MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,List.of(),List.of()));
        requireDepartmentCaseCurrent(outgoing,ref,department);
        return new MarketingHandoffReceiptAudit.SourceBoard(composite.status(),List.copyOf(rows));
    }

    /** 仅给可信内部调用查确切一项；不开放 Broker 拉取给终审人，也不出消费者或任务办理能力。 */
    boolean verifyOriginalBrokerEnqueue(long outgoing,Ref ref,HandoffFinalizeCaseEvidence.DepartmentProof department,
            PublicKey auth,String attempt,com.bkanent.common.a2a.workflow.PublicationBrokerReadProof.Channel channel,
            String brokerKeyId,PublicKey brokerKey,BrokerReadSource provider) {
        if (provider==null || brokerKey==null || brokerKey.equals(auth) || brokerKey.equals(marketingKey)
                || brokerKey.equals(sourceKey)) return false;
        AuthzRequestScope.requireOperation(READ_RECOVERY_SCOPE);
        var current=finalizeScope(outgoing,ref);
        var first=inspectReadableCaseSources(outgoing,ref,department);
        var ingress=AuthzRequestScope.requireCurrent();
        long at=clock.instant().getEpochSecond();
        long end=Math.min(Math.min(at+MarketingRecoveryInventoryProof.MAX_SECONDS,current.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        if(end<=at) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var originalSource=new MarketingBrokerPublicationSource(jdbc,mapper);
        var original=reads.execute(tx->originalSource.read(current.scope(),attempt));
        if(original==null) return false;
        var originalCase=new MarketingRecoveryInventoryProof.Request(current.scope(),UUID.randomUUID(),at,end);
        var request=com.bkanent.common.a2a.workflow.PublicationBrokerReadProof.request(
                new com.bkanent.common.a2a.workflow.PublicationBrokerReadProof.Request(originalCase,channel,original),
                marketingKeyId,issuer,clock.instant());
        var proof=provider.read(request);
        if(proof==null) return false;
        com.bkanent.common.a2a.workflow.PublicationBrokerReadProof.verifyResponse(request,proof,brokerKeyId,brokerKey,clock.instant());
        var latest=reads.execute(tx->originalSource.read(current.scope(),attempt));
        if(!original.equals(latest) || !first.equals(inspectReadableCaseSources(outgoing,ref,department))
                || !current.equals(finalizeScope(outgoing,ref))) throw conflict();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        com.bkanent.common.a2a.workflow.PublicationBrokerReadProof.verifyResponse(request,proof,brokerKeyId,brokerKey,clock.instant());
        return true; // 只验证该物理消息存在，不表示消费、外发或全案可办结。
    }

    @FunctionalInterface interface BrokerReadSource {
        com.bkanent.common.a2a.workflow.PublicationBrokerReadProof.Response read(
                com.bkanent.common.a2a.workflow.PublicationBrokerReadProof.RequestProof request);
    }

    private List<MarketingRecoveryInventoryProof.ClickAnchor> readClick(MarketingRecoveryInventoryProof.Request request) {
        return reads.execute(tx->new MarketingClickInventory(jdbc,mapper).read(request.scope(),
                java.time.Instant.ofEpochSecond(request.expiresAt()).toEpochMilli()));
    }

    @FunctionalInterface interface AgentClickSource {
        MarketingRecoveryInventoryProof.ClickProof read(RequestProof request);
    }

    private List<MarketingRecoveryInventoryProof.PrepareAnchor> readPrepare(MarketingRecoveryInventoryProof.Request request) {
        return reads.execute(tx->new MarketingPrepareInventory(jdbc,mapper).read(
                request.scope(),java.time.Instant.ofEpochSecond(request.expiresAt()).toEpochMilli()));
    }

    static final String PREPARE_RECEIPT_PATH="/internal/marketing/handoff/prepare-receipt/v1";

    static final class VerifiedPrepareReceiver {
        private final long company,department,actor,broker,expires;
        private final String command;
        private final MarketingHandoffSupplementalReceipt.Intent intent;

        private VerifiedPrepareReceiver(long company,long department,long actor,long broker,long expires,String command,MarketingHandoffSupplementalReceipt.Intent intent) {
            this.company=company;this.department=department;this.actor=actor;this.broker=broker;this.expires=expires;
            this.command=command;this.intent=intent;
        }
    }

    static VerifiedPrepareReceiver capturePrepareReceiver(MarketingHandoffSupplementalReceipt.Intent intent) {
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT);
        var verified=AuthzRequestScope.requireCurrent();
        var c=verified.context();
        var original=AuthzRequestScope.requireOriginalIngress();
        var binding=original.binding();
        var company=AuthzRequestScope.businessIdentity(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY);
        if (intent==null || company==null || company<1 || !"gateway".equals(binding.callerService())
                || !"marketing-content-service".equals(c.audience()) || !c.audience().equals(binding.audience())
                || !"POST".equals(binding.method()) || !PREPARE_RECEIPT_PATH.equals(binding.originalPath())
                || !PREPARE_RECEIPT_PATH.equals(binding.targetPath()) || !binding.query().isEmpty()
                || c.runId()!=null || c.sessionId()!=null || binding.runId()!=null || binding.sessionId()!=null
                || !binding.bodyHash().equals(AuthzCanonicalHash.bodyHash(intent.prepareBody()))) throw conflict();
        // 摘要包含本次已验证的接手人原请求绑定，旧读板/重放请求不能借签。
        return new VerifiedPrepareReceiver(company,MarketingHandoffScope.department(),AuthzRequestScope.actorId(),
                AuthzRequestScope.requireBrokerIdentity(),Math.min(binding.expiresAtEpochSecond(),
                        AuthzDeadlines.effectiveDeadline(c,verified.snapshot(),verified.freshness())),c.requestHash(),intent);
    }

    /** 仅返回本次命令精确内部能力；没有真实 Agent 活回调时无法写收讫。 */
    SupplementalReceiptAuthority verifyPrepareReceiptSource(long outgoing,Ref ref,HandoffFinalizeCaseEvidence.DepartmentProof department,
            VerifiedPrepareReceiver receiver,UUID attempt,AgentPrepareReceiptSource source) {
        if (receiver==null || attempt==null || source==null || sourceKey==null || sourceKey.equals(marketingKey)) throw unavailable();
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var current=finalizeScope(outgoing,ref);
        var currentScope=current.scope();
        if (receiver.company!=currentScope.company() || receiver.department!=currentScope.department()
                || receiver.actor!=currentScope.receiver()
                || receiver.broker!=gate.authorizeFinalize(outgoing).pair().subject().broker()) throw conflict();
        long at=clock.instant().getEpochSecond();
        var ingress=AuthzRequestScope.requireCurrent();
        long end=Math.min(Math.min(Math.min(at+MarketingRecoveryInventoryProof.MAX_SECONDS,current.until()),receiver.expires),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        if (end<=at) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var original=new MarketingRecoveryInventoryProof.Request(currentScope,attempt,at,end);
        var selection=new MarketingRecoveryInventoryProof.PrepareReceiptSelection(original,receiver.intent.itemRef(),
                receiver.intent.itemVersion(),receiver.command);
        var request=MarketingRecoveryInventoryProof.prepareReceiptRequest(selection,marketingKeyId,issuer);
        var before=readPrepare(original);
        final MarketingRecoveryInventoryProof.PrepareReceiptProof response;
        try { response=source.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var item=MarketingRecoveryInventoryProof.verifyPrepareReceiptProof(request,response,sourceKeyId,sourceKey,clock.instant());
        var after=readPrepare(original);
        MarketingPrepareInventory.requirePrepareReceiptMatch(original,before,after,item);
        requireDepartmentCaseCurrent(outgoing,ref,department);
        if (!current.equals(finalizeScope(outgoing,ref))) throw conflict();
        AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        MarketingRecoveryInventoryProof.verifyPrepareReceiptProof(request,response,sourceKeyId,sourceKey,clock.instant());
        var supplement=new SupplementalItem(MarketingHandoffSupplementalReceipt.PREPARE_KIND,item.opaqueRef(),item.versionDigest());
        var version=prepareSupplementVersion(department.scope(),supplement.opaqueRef(),supplement.versionDigest());
        if (!version.equals(receiver.intent.supplementVersion())) throw conflict();
        return new SupplementalReceiptAuthority(department.scope(),version,supplement,attempt,end,()->{
            // 由营销写事务在同一本库重新读原计划及原账号；不会把跨域取证说成一个分布式事务。
            var latest=new MarketingPrepareInventory(jdbc,mapper).read(original.scope(),
                    java.time.Instant.ofEpochSecond(original.expiresAt()).toEpochMilli());
            MarketingPrepareInventory.requirePrepareReceiptMatch(original,before,latest,item);
            MarketingRecoveryInventoryProof.verifyPrepareReceiptProof(request,response,sourceKeyId,sourceKey,clock.instant());
        });
    }

    static String prepareSupplementVersion(HandoffFinalizeCaseEvidence.Case scope,String ref,String version) {
        return AuthzCanonicalHash.bodyHash(("HANDOFF_PREPARE_SUPPLEMENT_V1\n"+scope.assignment()+"\n"
                +scope.assignmentVersion()+"\n"+scope.dutyVersion()+"\n"+scope.archiveVersion()+"\n"+scope.cutDigest()
                +"\n"+ref+"\n"+version).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private MarketingHandoffReceiptAudit.SourceItems prepareReceipts(HandoffFinalizeCaseEvidence.Case scope,
            MarketingHandoffReceiptAudit.SourceItems row) {
        var items=row.items().stream().map(item->{
            var version=prepareSupplementVersion(scope,item.opaqueRef(),item.version());
            Integer present=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_handoff_prepare_supplement_receipt
                    WHERE item_kind='PREPARE_WAIT' AND company_id=? AND department_id=? AND outgoing_id=? AND receiver_id=?
                      AND assignment_ref=? AND assignment_version=? AND duty_version=? AND archive_version=? AND cut_digest=?
                      AND supplement_version=? AND item_ref=? AND item_version=?
                      AND reviewer_id NOT IN (outgoing_id,receiver_id,?)
                    """,Integer.class,scope.company(),scope.department(),scope.outgoing(),scope.receiver(),scope.assignment().toString(),
                    scope.assignmentVersion(),scope.dutyVersion(),scope.archiveVersion(),scope.cutDigest(),version,item.opaqueRef(),
                    item.version(),scope.assigner());
            return new MarketingHandoffReceiptAudit.SourceItem(item.opaqueRef(),item.version(),Integer.valueOf(1).equals(present));
        }).toList();
        return new MarketingHandoffReceiptAudit.SourceItems(row.source(),row.coverage(),items,
                items.stream().filter(item->!item.received()).map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList());
    }

    @FunctionalInterface interface AgentPrepareReceiptSource {
        MarketingRecoveryInventoryProof.PrepareReceiptProof read(MarketingRecoveryInventoryProof.PrepareReceiptRequest request);
    }

    @FunctionalInterface interface AgentPrepareSource {
        MarketingRecoveryInventoryProof.PrepareProof read(RequestProof request);
    }

    private EnumeratedFlight matchOriginalInFlight(MarketingRecoveryInventoryProof.Request request,
            MarketingRecoveryInventoryProof.InFlightProof signed,MarketingRecoveryInventoryProof.Response old,
            AgentBoardObservation legacy) {
        if (signed.coverage()==MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN) return unprovenInFlight();
        var byJoin=new java.util.HashMap<String,LegacyFlight>();
        var byOriginal=legacy.observed().recovery().certifiedOriginalCommands().stream().collect(
                java.util.stream.Collectors.toUnmodifiableMap(item->List.of(item.originalRun(),item.originalRequest()),item->item));
        for (var row:old.candidates()) {
            var origin=row.origin();
            var pending=byOriginal.get(List.of(origin.run(),origin.request()));
            var join=MarketingRecoveryInventoryProof.inFlightJoin(request,row,null);
            if (pending==null || byJoin.putIfAbsent(join,new LegacyFlight(MarketingRecoveryInventoryProof.InFlightAction.SAVE,pending))!=null)
                return unprovenInFlight();
        }
        for (var row:old.returns()) {
            var origin=row.origin();
            var pending=byOriginal.get(List.of(origin.run(),origin.request()));
            var action=row.completion()==null?MarketingRecoveryInventoryProof.InFlightAction.RETURN
                    :row.price()==null?MarketingRecoveryInventoryProof.InFlightAction.APPROVE:MarketingRecoveryInventoryProof.InFlightAction.KEEP_PRICE;
            var join=MarketingRecoveryInventoryProof.inFlightJoin(request,null,row);
            if (pending==null || byJoin.putIfAbsent(join,new LegacyFlight(action,pending))!=null) return unprovenInFlight();
        }
        if (old.notClassifiable()>0 || byJoin.size()!=signed.items().size()) return unprovenInFlight();
        var items=new ArrayList<MarketingHandoffReceiptAudit.SourceItem>();
        for (var row:signed.items()) {
            var prior=byJoin.remove(row.challengeJoin());
            if (prior==null || prior.action()!=row.action()) return unprovenInFlight();
            var state=prior.pending().state();
            if (state!=State.SAVED_AWAITING_AGENT && state!=State.RETURNED_AWAITING_AGENT && state!=State.APPROVED_AWAITING_AGENT)
                return unprovenInFlight();
            // 只有同原保存、续办、受管回执及已出现在本案清单的当前稿版才合并；人工决定从不并入同稿。
            if (row.action()==MarketingRecoveryInventoryProof.InFlightAction.SAVE && legacy.represented().contains(prior.pending())) continue;
            items.add(new MarketingHandoffReceiptAudit.SourceItem(row.opaqueRef(),row.versionDigest(),false));
        }
        if (!byJoin.isEmpty()) return unprovenInFlight();
        var coverage=signed.coverage()==MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY
                ?MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY:MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS;
        return new EnumeratedFlight(true,new MarketingHandoffReceiptAudit.SourceItems("AGENT_ORIGINAL_IN_FLIGHT",coverage,
                List.copyOf(items),items.stream().map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList()));
    }

    private static EnumeratedFlight unprovenInFlight() {
        return new EnumeratedFlight(false,new MarketingHandoffReceiptAudit.SourceItems("AGENT_ORIGINAL_IN_FLIGHT",
                MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,List.of(),List.of()));
    }

    private record LegacyFlight(MarketingRecoveryInventoryProof.InFlightAction action,Pending pending) { }
    private record EnumeratedFlight(boolean complete,MarketingHandoffReceiptAudit.SourceItems row) { }

    @FunctionalInterface interface AgentInFlightSource {
        MarketingRecoveryInventoryProof.InFlightProof read(RequestProof request);
    }

    @FunctionalInterface interface AgentLiveReviewSource {
        MarketingRecoveryInventoryProof.ReviewInventoryProof read(RequestProof request);
    }

    record CustomerEnumerationBoardInput(HandoffFinalizeCaseEvidence.ReadPermit permit,String keyId,PublicKey key,
            CustomerEnumerationReader read) { }

    private static final java.util.Set<String> LISTING_ENUMERATED_KINDS=java.util.Set.of(
            com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_KIND,com.bkanent.common.authz.ListingDraftItemsEvidence.KIND,
            com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND,com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND,
            com.bkanent.common.authz.ListingDraftItemsEvidence.FORMAL_APPOINTMENT_KIND);

    record ListingEnumerationBoardInput(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof cut,
            String keyId,PublicKey key,ListingFiveItemsReader read,ListingPendingTransferReader pendingTransfer) {
        ListingEnumerationBoardInput(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof cut,
                String keyId,PublicKey key,ListingFiveItemsReader read) {
            this(permit,cut,keyId,key,read,null);
        }
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectCaseListingFiveItems(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,String authId,PublicKey auth,String listingId,PublicKey listing,
            ListingFiveItemsReader source) {
        if (source==null || auth==null || listing==null || auth.equals(listing) || auth.equals(marketingKey)
                || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,permit,five,authId,auth,listingId,listing,clock.instant());
        var initial=inspectReadableCaseSources(outgoing,ref,department);
        var first=readAllListingReceipts(department.scope());
        var fresh=com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsRequest(permit,five.sameSnapshotDigest(),marketingKeyId,issuer);
        final com.bkanent.common.authz.ListingDraftItemsEvidence.FiveItemsProof result;
        try { result=source.read(fresh); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var current=inspectReadableCaseSources(outgoing,ref,department);
        var second=readAllListingReceipts(department.scope());
        if (!first.equals(second) || !initial.equals(current)) throw conflict();
        var certain=com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFiveItemsProof(department,permit,five,fresh,result,
                authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        return listingProofRows(department,current,second,certain);
    }

    private MarketingHandoffReceiptAudit.SourceBoard listingProofRows(HandoffFinalizeCaseEvidence.DepartmentProof department,
            MarketingHandoffReceiptAudit.SourceBoard current,java.util.Map<ListingReceiptKey,UUID> second,
            com.bkanent.common.authz.ListingDraftItemsEvidence.FiveItemsProof certain) {
        var sources=new ArrayList<>(current.sources());
        for (var group:certain.groups()) {
            var rows=new ArrayList<MarketingHandoffReceiptAudit.SourceItem>();
            var missing=new ArrayList<String>();
            for (var entry:group.items()) {
                var item=new SupplementalItem(group.kind(),entry.opaqueRef(),entry.versionDigest());
                var version=switch(group.kind()) {
                    case com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_KIND -> listingPendingSupplementVersion(department.scope(),item);
                    case com.bkanent.common.authz.ListingDraftItemsEvidence.KIND -> listingDraftSupplementVersion(department.scope(),item);
                    case com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND -> listingReturnedSupplementVersion(department.scope(),item);
                    case com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND -> listingReturnedTransferSupplementVersion(department.scope(),item);
                    case com.bkanent.common.authz.ListingDraftItemsEvidence.FORMAL_APPOINTMENT_KIND -> listingFormalAppointmentSupplementVersion(department.scope(),item);
                    default -> throw conflict();
                };
                var key=new ListingReceiptKey(group.kind(),entry.opaqueRef(),entry.versionDigest(),version);
                boolean alreadyReceived=second.containsKey(key);
                if (!alreadyReceived) missing.add(entry.opaqueRef());
                rows.add(new MarketingHandoffReceiptAudit.SourceItem(entry.opaqueRef(),entry.versionDigest(),alreadyReceived));
            }
            sources.removeIf(row->group.kind().equals(row.source()));
            sources.add(new MarketingHandoffReceiptAudit.SourceItems(group.kind(),rows.isEmpty()
                    ?MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY:MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS,
                    List.copyOf(rows),List.copyOf(missing)));
        }
        // 只证明 Listing 的五种业务；其它来源、接任和全域办结继续按原阻断。
        return new MarketingHandoffReceiptAudit.SourceBoard(current.status(),List.copyOf(sources));
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectCaseListingPendingTransfers(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,String authId,PublicKey auth,String listingId,PublicKey listing,
            ListingPendingTransferReader pending) {
        if (pending==null || auth==null || listing==null || auth.equals(listing) || auth.equals(marketingKey)
                || listing.equals(marketingKey)) throw unavailable();
        requireDepartmentCaseCurrent(outgoing,ref,department);
        // 先前截点只提供期望摘要；只用新 Auth 短票下重新签出的截点验权，不续认旧签名。
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        String expectation=five.sameSnapshotDigest();
        var local=inspectReadableCaseSources(outgoing,ref,department);
        var receipts=readAllListingReceipts(department.scope());
        var old=com.bkanent.common.authz.ListingDraftItemsEvidence.fiveItemsRequest(permit,expectation,marketingKeyId,issuer);
        var request=com.bkanent.common.authz.ListingDraftItemsEvidence.pendingTransferRequest(permit,expectation,marketingKeyId,issuer);
        final com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle both;
        try { both=pending.read(new com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges(old,request)); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        if (both==null || both.cut()==null || !expectation.equals(both.cut().sameSnapshotDigest())) throw conflict();
        if (Objects.equals(five.permitHash(),both.cut().permitHash())) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var current=inspectReadableCaseSources(outgoing,ref,department);
        var liveReceipts=readAllListingReceipts(department.scope());
        if (!local.equals(current) || !receipts.equals(liveReceipts)) throw conflict();
        var verifiedFive=com.bkanent.common.authz.ListingDraftItemsEvidence.verifyFiveItemsProof(department,permit,both.cut(),old,
                both.five(),authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        var proof=com.bkanent.common.authz.ListingDraftItemsEvidence.verifyPendingTransferProof(department,permit,both.cut(),request,
                both.pending(),authId,auth,marketingKeyId,marketingKey,listingId,listing,clock.instant());
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var before=listingProofRows(department,current,liveReceipts,verifiedFive);
        // 只用原案同一接手人的当前版本回执；旧稿、异类型收讫和权限漂移均不消掉缺签。
        var items=proof.items().stream().map(x->{
            var item=new SupplementalItem(proof.kind(),x.opaqueRef(),x.versionDigest());
            var key=new ListingReceiptKey(proof.kind(),x.opaqueRef(),x.versionDigest(),
                    listingPendingTransferSupplementVersion(department.scope(),item));
            return new MarketingHandoffReceiptAudit.SourceItem(x.opaqueRef(),x.versionDigest(),liveReceipts.containsKey(key));
        }).toList();
        var found=new MarketingHandoffReceiptAudit.SourceItems(proof.kind(),items.isEmpty()
                ?MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY:MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS,
                items,items.stream().filter(x->!x.received()).map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList());
        var sources=new ArrayList<>(before.sources());
        sources.removeIf(row->proof.kind().equals(row.source()));
        sources.add(found);
        // 本条确认仅用于办结前只读清单；不把六类现证或签齐部分当成全域办结。
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,authId,auth,clock.instant());
        return new MarketingHandoffReceiptAudit.SourceBoard(before.status(),List.copyOf(sources));
    }

    @FunctionalInterface interface ListingPendingTransferReader {
        com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle read(
                com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges challenges);
    }

    private java.util.Map<ListingReceiptKey,UUID> readAllListingReceipts(HandoffFinalizeCaseEvidence.Case scope) {
        try {
            return Objects.requireNonNull(reads.execute(tx->{
                var values=jdbc.query("""
                        SELECT item_kind,item_ref,item_version,supplement_version,receipt_ref
                        FROM marketing_handoff_listing_supplement_receipt
                        WHERE company_id=? AND department_id=? AND outgoing_id=? AND receiver_id=?
                          AND assignment_ref=? AND assignment_version=? AND duty_version=? AND archive_version=? AND cut_digest=?
                        ORDER BY item_kind,item_ref,item_version,supplement_version LIMIT 385
                        """,(rs,n)->java.util.Map.entry(new ListingReceiptKey(rs.getString(1),rs.getString(2),
                        rs.getString(3),rs.getString(4)),UUID.fromString(rs.getString(5))),scope.company(),scope.department(),
                        scope.outgoing(),scope.receiver(),scope.assignment().toString(),scope.assignmentVersion(),scope.dutyVersion(),
                        scope.archiveVersion(),scope.cutDigest());
                // 六类各最多六十四项，超界只表示不能证明完整，不截断造成漏签。
                if (values.size()>384) throw unavailable();
                var result=new java.util.HashMap<ListingReceiptKey,UUID>();
                for (var row:values) if (result.putIfAbsent(row.getKey(),row.getValue())!=null) throw conflict();
                return java.util.Map.copyOf(result);
            }));
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException failed) {
            throw unavailable();
        }
    }

    private record ListingReceiptKey(String kind,String ref,String itemVersion,String supplementVersion) { }

    @FunctionalInterface interface ListingFiveItemsReader {
        com.bkanent.common.authz.ListingDraftItemsEvidence.FiveItemsProof read(
                com.bkanent.common.authz.ListingDraftItemsEvidence.Request request);
    }

    private static MarketingHandoffReceiptAudit.SourceItems supplementBoardRow(SupplementalReceiptReview verified,String source) {
        var item=new MarketingHandoffReceiptAudit.SourceItem(verified.item().opaqueRef(),verified.item().versionDigest(),
                "RECEIVED".equals(verified.receiptState()));
        return new MarketingHandoffReceiptAudit.SourceItems(source,MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,
                List.of(item),item.received()?List.of():List.of(item.opaqueRef()));
    }

    record ListingBoardInput(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof five,
            HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest selected,
            HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof original,String sourceKeyId,PublicKey sourceKey,
            ListingPendingItemReader source,SupplementalGrantCheck live) { }
    record ListingDraftBoardInput(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof five,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Request selected,
            com.bkanent.common.authz.ListingDraftItemsEvidence.Proof original,String opaqueRef,String sourceKeyId,PublicKey sourceKey,
            DraftItemsReader source,SupplementalGrantCheck live) { }
    record CustomerBoardInput(HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest selected,HandoffFinalizeCaseEvidence.CustomerInquiryItemProof original,
            String sourceKeyId,PublicKey sourceKey,SupplementalItemReader source,SupplementalGrantCheck live) { }

    /** 仅分列同一案的各域有限证据，不合成共同截点、可签清单或办结。 */
    CaseDomainDiagnostic diagnoseCaseDomains(long outgoing,Ref ref,HandoffFinalizeCaseEvidence.DepartmentProof department,
            CaseDomainInputs inputs,BusinessTrust trust,DomainGrantCheck live,BlockerSource agent) {
        requireDepartmentCaseCurrent(outgoing,ref,department);
        var original=finalizeScope(outgoing,ref);
        var rows=new java.util.EnumMap<CaseDomain,DomainState>(CaseDomain.class);
        for (var domain:CaseDomain.values()) rows.put(domain,DomainState.UNPROVEN);
        var permits=new java.util.EnumMap<CaseDomain,HandoffFinalizeCaseEvidence.ReadPermit>(CaseDomain.class);
        if (inputs!=null) {
            if (inputs.listing()!=null) permits.put(CaseDomain.LISTING_BASE_THREE,inputs.listing().permit());
            if (inputs.additional()!=null) permits.put(CaseDomain.LISTING_ADDITIONAL_TWO,inputs.additional().permit());
            if (inputs.customer()!=null) permits.put(CaseDomain.CUSTOMER_OPEN_INQUIRY,inputs.customer().permit());
            if (inputs.five()!=null) permits.put(CaseDomain.LISTING_FIVE_COMMON_CUT,inputs.five().permit());
        }
        if (!permits.isEmpty()) {
            if (trust==null || live==null || !trust.distinctFrom(marketingKey)) throw unavailable();
            var seen=new java.util.HashSet<UUID>();
            HandoffFinalizeCaseEvidence.ReadPermit first=null;
            for (var entry:permits.entrySet()) {
                var permit=entry.getValue();
                verifyDomainPermit(department,entry.getKey(),permit,trust);
                if (!seen.add(permit.nonce())) throw conflict();
                if (first==null) first=permit;
                else if (!first.store().equals(permit.store()) || !first.grantId().equals(permit.grantId())
                        || first.grantVersion()!=permit.grantVersion() || first.permissionRevision()!=permit.permissionRevision()) throw conflict();
            }
            // 只接受真实域签名，不接受调用方声明“已证”或拿另一个截点的摘要补齐。
            if (inputs.listing()!=null) {
                var store=HandoffFinalizeCaseEvidence.verifyListing(department,inputs.listing().proof(),trust.listingId(),trust.listing());
                if (!inputs.listing().permit().store().matches(store)) throw conflict();
            }
            if (inputs.additional()!=null) HandoffFinalizeCaseEvidence.verifyListingAdditionalProof(
                    department,inputs.additional().permit(),inputs.additional().proof(),trust.authId(),trust.auth(),
                    trust.listingId(),trust.listing(),clock.instant());
            if (inputs.customer()!=null) HandoffFinalizeCaseEvidence.verifyCustomerInquiryProof(
                    department,inputs.customer().permit(),inputs.customer().proof(),trust.authId(),trust.auth(),
                    trust.customerId(),trust.customer(),clock.instant());
            if (inputs.five()!=null) HandoffFinalizeCaseEvidence.verifyListingFiveProof(
                    department,inputs.five().permit(),inputs.five().proof(),trust.authId(),trust.auth(),
                    trust.listingId(),trust.listing(),clock.instant());
            for (var entry:permits.entrySet()) {
                confirmDiagnosticDomain(outgoing,ref,department,entry.getKey(),entry.getValue(),trust,live);
                rows.put(entry.getKey(),DomainState.VERIFIED_PARTIAL);
            }
        }
        RequestProof agentRequest=null;
        MarketingRecoveryInventoryProof.BlockerProof agentReply=null;
        if (agent!=null) {
            long now=clock.instant().getEpochSecond();
            var ingress=AuthzRequestScope.requireCurrent();
            long until=Math.min(Math.min(now+5,original.until()),AuthzDeadlines.effectiveDeadline(
                    ingress.context(),ingress.snapshot(),ingress.freshness()));
            if (until<=now) throw new AuthzException(AuthzErrorCode.EXPIRED);
            if (sourceKey==null || sourceKey.equals(marketingKey) || (!permits.isEmpty()
                    && (sourceKey.equals(trust.auth()) || sourceKey.equals(trust.listing()) || sourceKey.equals(trust.customer())))) {
                throw unavailable();
            }
            agentRequest=MarketingRecoveryInventoryProof.blockerRequest(new MarketingRecoveryInventoryProof.Request(
                    original.scope(),UUID.randomUUID(),now,until),marketingKeyId,issuer);
            try { agentReply=agent.check(agentRequest); }
            catch (AuthzException denied) { throw denied; }
            catch (RuntimeException failed) { throw unavailable(); }
            if (agentReply==null) throw unavailable();
            var blocked=MarketingRecoveryInventoryProof.verifyBlockerResponse(agentRequest,agentReply,sourceKeyId,sourceKey,clock.instant());
            rows.put(CaseDomain.AGENT_BLOCKER_SCAN,blocked?DomainState.BLOCKER_PRESENT:DomainState.NO_BLOCKER_IN_CHECKED_SLICE);
        }
        requireDepartmentCaseCurrent(outgoing,ref,department);
        if (!original.equals(finalizeScope(outgoing,ref))) throw conflict();
        if (agentRequest!=null) MarketingRecoveryInventoryProof.verifyBlockerResponse(
                agentRequest,agentReply,sourceKeyId,sourceKey,clock.instant());
        for (var entry:permits.entrySet()) verifyDomainPermit(department,entry.getKey(),entry.getValue(),trust);

        var blockers=new ArrayList<CaseBlocker>();
        if (rows.get(CaseDomain.LISTING_BASE_THREE)==DomainState.UNPROVEN) blockers.add(CaseBlocker.LISTING_BASE_UNPROVEN);
        if (rows.get(CaseDomain.LISTING_ADDITIONAL_TWO)==DomainState.UNPROVEN) blockers.add(CaseBlocker.LISTING_ADDITIONAL_UNPROVEN);
        if (rows.get(CaseDomain.CUSTOMER_OPEN_INQUIRY)==DomainState.UNPROVEN) blockers.add(CaseBlocker.CUSTOMER_INQUIRY_UNPROVEN);
        var agentState=rows.get(CaseDomain.AGENT_BLOCKER_SCAN);
        if (agentState==DomainState.UNPROVEN) blockers.add(CaseBlocker.AGENT_SCAN_UNPROVEN);
        if (agentState==DomainState.BLOCKER_PRESENT) blockers.add(CaseBlocker.AGENT_CURRENT_BLOCKER);
        // 只有 Listing 当前同截点正本消除此码；旧两份答证不合并，其他办结条件也不随之解除。
        if (rows.get(CaseDomain.LISTING_FIVE_COMMON_CUT)!=DomainState.VERIFIED_PARTIAL) {
            blockers.add(CaseBlocker.LISTING_COMMON_SNAPSHOT_UNPROVEN);
        }
        blockers.addAll(List.of(CaseBlocker.ALL_OPEN_WORK_SOURCES_UNPROVEN,
                CaseBlocker.COMPLETE_ITEMIZED_RECEIPTS_UNPROVEN,CaseBlocker.FORMAL_SUCCESSION_UNVERIFIED));
        return new CaseDomainDiagnostic("INCOMPLETE_INVENTORY",Map.copyOf(rows),List.copyOf(blockers));
    }

    private void verifyDomainPermit(HandoffFinalizeCaseEvidence.DepartmentProof department,CaseDomain domain,
            HandoffFinalizeCaseEvidence.ReadPermit permit,BusinessTrust trust) {
        var now=clock.instant();
        switch (domain) {
            case LISTING_BASE_THREE -> HandoffFinalizeCaseEvidence.verifyReadPermit(department,permit,trust.authId(),trust.auth(),now);
            case LISTING_ADDITIONAL_TWO -> HandoffFinalizeCaseEvidence.verifyListingAdditionalReadPermit(department,permit,trust.authId(),trust.auth(),now);
            case LISTING_FIVE_COMMON_CUT -> HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,permit,trust.authId(),trust.auth(),now);
            case CUSTOMER_OPEN_INQUIRY -> HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,trust.authId(),trust.auth(),now);
            case AGENT_BLOCKER_SCAN -> throw conflict();
        }
    }

    private void confirmDiagnosticDomain(long outgoing,Ref ref,HandoffFinalizeCaseEvidence.DepartmentProof department,CaseDomain domain,
            HandoffFinalizeCaseEvidence.ReadPermit permit,BusinessTrust trust,DomainGrantCheck live) {
        var challenge=UUID.randomUUID();
        var mark=switch (domain) {
            case LISTING_BASE_THREE -> recheckDepartedListingRead(outgoing,ref,department,permit,challenge,trust.authId(),trust.auth());
            case LISTING_ADDITIONAL_TWO -> recheckDepartedListingAdditionalRead(outgoing,ref,department,permit,challenge,trust.authId(),trust.auth());
            case LISTING_FIVE_COMMON_CUT -> recheckDepartedListingFiveRead(outgoing,ref,department,permit,challenge,trust.authId(),trust.auth());
            case CUSTOMER_OPEN_INQUIRY -> recheckDepartedCustomerRead(outgoing,ref,department,permit,challenge,trust.authId(),trust.auth());
            case AGENT_BLOCKER_SCAN -> throw conflict();
        };
        final HandoffFinalizeCaseEvidence.LiveCheck checked;
        try { checked=live.confirm(domain,challenge,mark); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var now=clock.instant();
        switch (domain) {
            case LISTING_BASE_THREE -> HandoffFinalizeCaseEvidence.verifyLiveAuth(permit,challenge,checked,now,trust.authId(),trust.auth());
            case LISTING_ADDITIONAL_TWO -> HandoffFinalizeCaseEvidence.verifyListingAdditionalLiveAuth(permit,challenge,checked,now,trust.authId(),trust.auth());
            case LISTING_FIVE_COMMON_CUT -> HandoffFinalizeCaseEvidence.verifyListingFiveLiveAuth(permit,challenge,checked,now,trust.authId(),trust.auth());
            case CUSTOMER_OPEN_INQUIRY -> HandoffFinalizeCaseEvidence.verifyCustomerLiveAuth(permit,challenge,checked,now,trust.authId(),trust.auth());
            case AGENT_BLOCKER_SCAN -> throw conflict();
        }
    }

    enum CaseDomain { LISTING_BASE_THREE, LISTING_ADDITIONAL_TWO, LISTING_FIVE_COMMON_CUT, CUSTOMER_OPEN_INQUIRY, AGENT_BLOCKER_SCAN }
    enum DomainState { UNPROVEN, VERIFIED_PARTIAL, NO_BLOCKER_IN_CHECKED_SLICE, BLOCKER_PRESENT }
    enum CaseBlocker {
        LISTING_BASE_UNPROVEN, LISTING_ADDITIONAL_UNPROVEN, CUSTOMER_INQUIRY_UNPROVEN, AGENT_SCAN_UNPROVEN, AGENT_CURRENT_BLOCKER,
        LISTING_COMMON_SNAPSHOT_UNPROVEN, ALL_OPEN_WORK_SOURCES_UNPROVEN, COMPLETE_ITEMIZED_RECEIPTS_UNPROVEN, FORMAL_SUCCESSION_UNVERIFIED
    }
    record DiagnosticListing(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingProof proof) { }
    record DiagnosticAdditional(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingAdditionalProof proof) { }
    record DiagnosticCustomer(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.CustomerInquiryProof proof) { }
    record DiagnosticFive(HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof proof) { }
    record CaseDomainInputs(DiagnosticListing listing,DiagnosticAdditional additional,DiagnosticCustomer customer,DiagnosticFive five) {
        CaseDomainInputs(DiagnosticListing listing,DiagnosticAdditional additional,DiagnosticCustomer customer) {
            this(listing,additional,customer,null);
        }
    }
    record CaseDomainDiagnostic(String status,Map<CaseDomain,DomainState> domains,List<CaseBlocker> blockers) { }
    @FunctionalInterface interface DomainGrantCheck {
        HandoffFinalizeCaseEvidence.LiveCheck confirm(CaseDomain domain,UUID challenge,HandoffFinalizeCaseEvidence.LiveCheck marketing);
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    record BusinessTrust(String authId,PublicKey auth,String listingId,PublicKey listing,String customerId,PublicKey customer) {
        boolean distinctFrom(PublicKey marketing) {
            return authId!=null && listingId!=null && customerId!=null && auth!=null && listing!=null && customer!=null
                    && !auth.equals(listing) && !auth.equals(customer) && !listing.equals(customer)
                    && !auth.equals(marketing) && !listing.equals(marketing) && !customer.equals(marketing);
        }
    }
    @FunctionalInterface interface BusinessGrantCheck {
        BusinessLive confirm(UUID listingChallenge,HandoffFinalizeCaseEvidence.LiveCheck marketingForListing,
                             UUID customerChallenge,HandoffFinalizeCaseEvidence.LiveCheck marketingForCustomer);
    }
    record BusinessLive(HandoffFinalizeCaseEvidence.LiveCheck listing,HandoffFinalizeCaseEvidence.LiveCheck customer) { }
    record PartialBusinessEvidence(String coverage,String digest) { }

    private Scoped finalizeScope(long outgoing, Ref ref) {
        if (!"marketing-content-service".equals(AuthzRequestScope.requireCurrent().context().audience())
                || ref == null || ref.department() != MarketingHandoffScope.department()) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        return Objects.requireNonNull(reads.execute(tx -> {
            var current = gate.authorizeFinalize(outgoing);
            var cut = archive.currentFinalizeCut(outgoing, ref, current);
            var pair = current.pair();
            var who = pair.subject();
            return new Scoped(new Scope(who.company(), ref.department(), who.outgoing(), who.receiver(),
                    AuthzRequestScope.actorId(), ref.assignment(), pair.assignment().version(), pair.duty().version(),
                    ref.version(), cut.digest()), gate.recheck(current).getEpochSecond(), gate.assignmentAdministrator(current));
        }));
    }

    interface BlockerSource {
        MarketingRecoveryInventoryProof.BlockerProof check(RequestProof request);
    }

    RequestProof begin(long outgoing, Ref ref) {
        var scoped = currentScope(outgoing, ref);
        var ingress = AuthzRequestScope.requireCurrent();
        long now = clock.instant().getEpochSecond();
        long expires = Math.min(Math.min(now + MarketingRecoveryInventoryProof.MAX_SECONDS, scoped.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(), ingress.snapshot(), ingress.freshness()));
        if (expires <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return MarketingRecoveryInventoryProof.request(new MarketingRecoveryInventoryProof.Request(
                scoped.scope(), UUID.randomUUID(), now, expires), marketingKeyId, issuer);
    }

    Result inspect(long outgoing, Ref ref, RequestProof request, ResponseProof response) {
        return inspect(outgoing, ref, request, response, List.of()).recovery();
    }

    private Observed inspect(long outgoing, Ref ref, RequestProof request, ResponseProof response,
            List<MarketingSaveLineage.MarketingSave> archivedSaves) {
        return observeRecovery(request,response,archivedSaves,()->currentScope(outgoing,ref));
    }

    private Observed observeRecovery(RequestProof request,ResponseProof response,
            List<MarketingSaveLineage.MarketingSave> archivedSaves,java.util.function.Supplier<Scoped> current) {
        if (response == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var scoped = current.get();
        var original = MarketingRecoveryInventoryProof.verifyRequest(request, marketingKeyId, marketingKey, clock.instant());
        if (!scoped.scope().equals(original.scope())) throw conflict();
        var observed = MarketingRecoveryInventoryProof.verifyResponse(request, response, sourceKeyId, sourceKey, clock.instant());
        Map<DraftVersion, List<LinkedCommand>> groups = new LinkedHashMap<>();
        Map<DraftVersion, MarketingSaveLineage.Origin> archivedOrigins = new LinkedHashMap<>();
        for (var saved : archivedSaves) {
            var item = saved.outcome();
            var key = new DraftVersion(item.content(), item.revision(), item.hash());
            if (archivedOrigins.putIfAbsent(key, saved.origin()) != null) throw conflict();
        }
        List<Pending> rows;
        try {
            // 两库不是同一快照；这里只以真实稿版和原回执做关联，不从缺键推断从未保存。
            rows = Objects.requireNonNull(reads.execute(tx -> java.util.stream.Stream.concat(
                    observed.candidates().stream().map(candidate -> {
                var originalSaved = MarketingSaveLineageReader.read(jdbc, mapper, candidate.origin()).orElse(null);
                var linked = MarketingSaveLineage.compare(candidate, originalSaved);
                var state = switch (linked) {
                    case SAVED_AGENT_OUTCOME_UNKNOWN -> State.SAVED_AWAITING_AGENT;
                    case HISTORICAL_ONLY -> State.HISTORICAL_SAVE_NOT_CURRENT;
                    default -> State.NO_TRUSTED_SAVED_REVISION;
                };
                var pending = new Pending(candidate.origin().run(), candidate.origin().request(), state);
                if (state == State.SAVED_AWAITING_AGENT && archivedSaves.contains(originalSaved)) {
                    // 原范围、续办、原回执与归档现稿全部相同，才把待核命令挂到这份稿；不增加另一个事项。
                    var saved = originalSaved.outcome();
                    var key = new DraftVersion(saved.content(), saved.revision(), saved.hash());
                    addLink(groups, key, new LinkedCommand(pending, Kind.SAVE, null, saved.receipt()));
                }
                return pending;
            }), observed.returns().stream().map(candidate -> {
                var receipt = MarketingReturnLineageReader.read(jdbc, mapper, candidate).orElse(null);
                var state = candidate.completion() == null
                        ? (receipt == null ? State.NO_TRUSTED_RETURN_RECEIPT
                            : receipt.currentRevision() ? State.RETURNED_AWAITING_AGENT : State.HISTORICAL_RETURN_NOT_CURRENT)
                        : (receipt == null ? State.NO_TRUSTED_APPROVAL_RECEIPT
                            : receipt.currentRevision() ? State.APPROVED_AWAITING_AGENT : State.HISTORICAL_APPROVAL_NOT_CURRENT);
                var origin = candidate.origin();
                var pending = new Pending(origin.run(), origin.request(), state);
                if (receipt != null && receipt.currentRevision()) {
                    var key = new DraftVersion(candidate.content(), candidate.revision(), candidate.contentHash());
                    var archivedOrigin = archivedOrigins.get(key);
                    // 审核和保存使用不同原请求；同流程、原组织和稿版均一致，且原决定回执已在营销域核实，才合并。
                    if (sameWorkflowScope(archivedOrigin, origin)) {
                        var kind = candidate.completion() == null ? Kind.RETURN
                                : candidate.price() == null ? Kind.APPROVE : Kind.KEEP_DRAFT_PRICE;
                        addLink(groups, key, new LinkedCommand(pending, kind, candidate.decision(), receipt.resultMessage()));
                    }
                }
                return pending;
            })).toList()));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if (!scoped.equals(current.get())) throw conflict();
        MarketingRecoveryInventoryProof.verifyResponse(request, response, sourceKeyId, sourceKey, clock.instant());
        var recovery = new Result(rows, observed.notClassifiable(), observed.observedAt(),
                Coverage.ORIGINAL_SCOPE_AND_OTHER_SOURCES_NOT_PROVEN_COMPLETE);
        return new Observed(recovery, groups.entrySet().stream()
                .map(group -> new LinkedWorkflowDraft(group.getKey(), group.getValue())).toList());
    }

    MarketingHandoffReceiptAudit.SourceBoard inspectAgentCaseSource(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,AgentBoardSource source) {
        if (source==null) throw unavailable();
        return inspectUnifiedCaseSourceBoard(outgoing,ref,department,null,null,null,null,source);
    }

    private AgentBoardObservation observeAgentCaseSource(long outgoing,Ref ref,
            HandoffFinalizeCaseEvidence.DepartmentProof department,AgentBoardSource source,
            MarketingHandoffReceiptAudit.SourceBoard local) {
        var current=finalizeScope(outgoing,ref);
        var archived=Objects.requireNonNull(reads.execute(tx->archive.currentFinalizeCut(outgoing,ref,gate.authorizeFinalize(outgoing))));
        var ingress=AuthzRequestScope.requireCurrent();
        long issued=clock.instant().getEpochSecond();
        long end=Math.min(Math.min(issued+MarketingRecoveryInventoryProof.MAX_SECONDS,current.until()),
                AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
        if (end<=issued) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var request=MarketingRecoveryInventoryProof.request(new MarketingRecoveryInventoryProof.Request(
                current.scope(),UUID.randomUUID(),issued,end),marketingKeyId,issuer);
        final ResponseProof response;
        try { response=source.read(request); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        var observed=observeRecovery(request,response,archived.payload().workflowSaves(),()->finalizeScope(outgoing,ref));
        var base=department.scope();
        var rows=local.sources().stream().filter(row->"MARKETING_WORKFLOW_DRAFTS".equals(row.source()))
                .flatMap(row->row.items().stream()).map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        // 仅可接稿已在同案清单且原 SAVE 因果已核实才去重；退回、批准与原价处理是不同动作。
        var represented=observed.linked().stream()
                .filter(link->rows.contains(sourceBoardOpaque(base,"REF","WORKFLOW_DRAFT:"+link.draft().contentId())))
                .flatMap(link->link.commands().stream()).filter(link->link.kind()==Kind.SAVE).map(LinkedCommand::command)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        var items=observed.recovery().certifiedOriginalCommands().stream().filter(command->!represented.contains(command))
                .map(command->{
                    var raw=command.originalRun()+"\n"+command.originalRequest();
                    return new MarketingHandoffReceiptAudit.SourceItem(sourceBoardOpaque(base,"AGENT_REF",raw),
                            sourceBoardOpaque(base,"AGENT_VERSION",raw+"\n"+command.state()),false);
                }).sorted(java.util.Comparator.comparing(MarketingHandoffReceiptAudit.SourceItem::opaqueRef)).toList();
        // 活动占用、旧无原属和未分类仍未证；媒体和两个业务域的已有发现不受影响。
        return new AgentBoardObservation(current,request,response,new MarketingHandoffReceiptAudit.SourceItems(
                "AGENT_RECOVERY",MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN,
                items,items.stream().map(MarketingHandoffReceiptAudit.SourceItem::opaqueRef).toList()),observed,represented);
    }

    private record AgentBoardObservation(Scoped scope,RequestProof request,ResponseProof response,
            MarketingHandoffReceiptAudit.SourceItems row,Observed observed,java.util.Set<Pending> represented) { }

    @FunctionalInterface interface AgentBoardSource { ResponseProof read(RequestProof request); }

    private static boolean sameWorkflowScope(MarketingSaveLineage.Origin archived, MarketingSaveLineage.Origin decision) {
        return archived != null && archived.company() == decision.company()
                && archived.department() == decision.department() && archived.actor().equals(decision.actor())
                && archived.run().equals(decision.run());
    }

    private static void addLink(Map<DraftVersion, List<LinkedCommand>> groups, DraftVersion draft, LinkedCommand command) {
        groups.computeIfAbsent(draft, ignored -> new ArrayList<>()).add(command);
    }

    ClosureDiagnostic inspectClosure(long outgoing, Ref ref, RequestProof request, ResponseProof response) {
        // 两个账源各验本次权限和当前归档。先核对本地签收，再验 Agent 短期回执，任一缺证不作零。
        var receipts = new MarketingHandoffReceiptAudit(jdbc, clock).inspect(outgoing, ref);
        var current = currentScope(outgoing, ref);
        var archived = archive.read(outgoing, ref);
        List<HandoffDraft> exactTradeDrafts;
        try {
            exactTradeDrafts = Objects.requireNonNull(reads.execute(tx -> {
                var exact = TradeMarketingDraftRecoveryService.readScopedUnsubmittedOrReturned(jdbc, outgoing,
                        current.scope().company(), current.scope().department(), 500);
                // 证据只能补充本次归档中同一稿版和状态，不把随后新建的稿混进旧归档。
                if (!archived.payload().tradeDrafts().containsAll(exact)) throw conflict();
                return exact;
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        var observed = inspect(outgoing, ref, request, response, archived.payload().workflowSaves());
        if (!current.equals(currentScope(outgoing, ref))) throw conflict();
        // 保留原命令审计视图；清单里每个确切稿版只占一行，其命令不再出现在独立待核项。
        var associated = observed.linked().stream().flatMap(item -> item.commands().stream())
                .map(LinkedCommand::command).collect(java.util.stream.Collectors.toSet());
        var unlinked = observed.recovery().certifiedOriginalCommands().stream()
                .filter(command -> !associated.contains(command)).toList();
        return new ClosureDiagnostic(receipts, observed.recovery(), exactTradeDrafts, observed.linked(), unlinked, List.of(
                ClosureGap.AGENT_LEGACY_ORIGINAL_SCOPE_UNPROVEN,
                ClosureGap.OTHER_OPEN_WORK_SOURCES_UNPROVEN,
                ClosureGap.SUCCESSOR_ACTION_AND_FORMAL_CLOSE_UNVERIFIED));
    }

    private Scoped currentScope(long outgoing, Ref ref) {
        AuthzRequestScope.requireOperation(READ_RECOVERY_SCOPE);
        if (!"marketing-content-service".equals(AuthzRequestScope.requireCurrent().context().audience())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        var current = gate.authorize(outgoing);
        archive.requireCurrent(outgoing, ref);
        var snapshot = archive.read(outgoing, ref);
        var pair = current.pair();
        var who = pair.subject();
        var scope = new Scope(who.company(), ref.department(), who.outgoing(), who.receiver(), AuthzRequestScope.actorId(),
                ref.assignment(), pair.assignment().version(), pair.duty().version(), ref.version(), snapshot.digest());
        return new Scoped(scope, gate.recheck(current).getEpochSecond());
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    enum State {
        SAVED_AWAITING_AGENT, NO_TRUSTED_SAVED_REVISION, HISTORICAL_SAVE_NOT_CURRENT,
        RETURNED_AWAITING_AGENT, NO_TRUSTED_RETURN_RECEIPT, HISTORICAL_RETURN_NOT_CURRENT,
        APPROVED_AWAITING_AGENT, NO_TRUSTED_APPROVAL_RECEIPT, HISTORICAL_APPROVAL_NOT_CURRENT
    }

    enum Coverage { ORIGINAL_SCOPE_AND_OTHER_SOURCES_NOT_PROVEN_COMPLETE }

    record Pending(String originalRun, String originalRequest, State state) { }

    record Result(List<Pending> certifiedOriginalCommands, int sameScopeNotClassifiable, long agentObservedEpochSecond,
                  Coverage coverage) { }

    enum ClosureGap {
        AGENT_LEGACY_ORIGINAL_SCOPE_UNPROVEN,
        OTHER_OPEN_WORK_SOURCES_UNPROVEN,
        SUCCESSOR_ACTION_AND_FORMAL_CLOSE_UNVERIFIED
    }

    record DraftVersion(String contentId, long revision, String digest) { }

    enum Kind { SAVE, RETURN, APPROVE, KEEP_DRAFT_PRICE }

    record LinkedCommand(Pending command, Kind kind, String originalDecision, String originalDomainReceipt) { }

    record LinkedWorkflowDraft(DraftVersion draft, List<LinkedCommand> commands) {
        LinkedWorkflowDraft { commands = List.copyOf(commands); }
    }

    record ClosureDiagnostic(MarketingHandoffReceiptAudit.Result localReceipts, Result agentRecovery,
                             List<HandoffDraft> exactTradeDrafts, List<LinkedWorkflowDraft> linkedWorkflowDrafts,
                             List<Pending> unlinkedCommands, List<ClosureGap> gaps) {
        ClosureDiagnostic {
            exactTradeDrafts = List.copyOf(exactTradeDrafts);
            linkedWorkflowDrafts = List.copyOf(linkedWorkflowDrafts);
            unlinkedCommands = List.copyOf(unlinkedCommands);
            gaps = List.copyOf(gaps);
        }
    }

    private record Observed(Result recovery, List<LinkedWorkflowDraft> linked) { }

    private record Scoped(Scope scope, long until, long assigner) {
        private Scoped(Scope scope,long until) { this(scope,until,0); }
    }
}
