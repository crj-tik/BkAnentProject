package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import com.bkanent.common.authz.ListingDraftItemsEvidence;
import com.bkanent.common.authz.MarketingHandoffFirstView;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 同交接案只证明精确的本人咨询切片；无接口、无档案、无跨库全量与正式办结。 */
final class CustomerHandoffInquiryCase {
    private final JdbcTemplate jdbc;
    private final CustomerInquiryHandoffFacts facts;
    private final TransactionTemplate transaction;

    CustomerHandoffInquiryCase(JdbcTemplate jdbc) {
        this.jdbc=Objects.requireNonNull(jdbc);
        this.facts=new CustomerInquiryHandoffFacts(jdbc);
        this.transaction=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        transaction.setReadOnly(true);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(4);
    }

    HandoffFinalizeCaseEvidence.CustomerInquiryProof inspectDeparted(
            HandoffFinalizeCaseEvidence.DepartmentProof department, HandoffFinalizeCaseEvidence.ReadPermit permit,
            String marketingId, PublicKey marketing, String authId, PublicKey auth,
            String customerId, PrivateKey customer, Gate gate, Clock clock) {
        var digest=project(department,permit,marketingId,marketing,authId,auth,gate,clock,null);
        return HandoffFinalizeCaseEvidence.issueCustomerInquiryProof(permit,digest,customerId,customer);
    }

    HandoffFinalizeCaseEvidence.CustomerInquiryItemProof inspectSelectedDeparted(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest selection,
            String marketingId,PublicKey marketing,String authId,PublicKey auth,
            String customerId,PrivateKey customer,Gate gate,Clock clock) {
        HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemRequest(permit,selection,marketingId,marketing);
        var digest=project(department,permit,marketingId,marketing,authId,auth,gate,clock,selection.selection());
        HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemRequest(permit,selection,marketingId,marketing);
        var opaque=HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(department,selection.selection().inquiry(),customerId,customer);
        return HandoffFinalizeCaseEvidence.issueCustomerInquiryItemProof(selection,opaque,digest,customerId,customer);
    }

    HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof enumerateDepartedOpen(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest request,String marketingId,PublicKey marketing,String authId,
            PublicKey auth,String customerId,PrivateKey customer,Gate gate,Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || gate==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryRequest(permit,request,marketingId,marketing);
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        var first=readOpenItems(scope,permit);
        if (first==null) throw unavailable();
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        var latest=readOpenItems(scope,permit);
        if (!first.equals(latest)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        // 关闭的原咨询仍可锁定历史所属，但永不进入开放组；确证零项与无可信锚分开。
        var anonymized=latest.stream().map(item->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(department,item.inquiryId(),customerId,customer),
                itemVersion(scope,permit.store(),item))).sorted(java.util.Comparator.comparing(
                com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryProof(request,anonymized,customerId,customer);
    }

    HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof enumerateDepartedOpenAssets(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest request,String marketingId,PublicKey marketing,String authId,
            PublicKey auth,String customerId,PrivateKey customer,Gate gate,Clock clock,CustomerInquiryCommandReceiptStore receipts) {
        return enumerateOpenAssets(department,permit,request,marketingId,marketing,authId,auth,customerId,customer,gate,clock,receipts,false);
    }

    HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof enumerateMovedOpenAssets(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest request,String marketingId,PublicKey marketing,String authId,
            PublicKey auth,String customerId,PrivateKey customer,Gate gate,Clock clock,CustomerInquiryCommandReceiptStore receipts) {
        return enumerateOpenAssets(department,permit,request,marketingId,marketing,authId,auth,customerId,customer,gate,clock,receipts,true);
    }

    private HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof enumerateOpenAssets(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest request,String marketingId,PublicKey marketing,String authId,
            PublicKey auth,String customerId,PrivateKey customer,Gate gate,Clock clock,CustomerInquiryCommandReceiptStore receipts,boolean moved) {
        if (marketing==null || auth==null || marketing.equals(auth) || gate==null || receipts==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        verifyAssetReadPermit(department,permit,authId,auth,clock,moved);
        HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryAssetRequest(permit,request,marketingId,marketing);
        live(permit,marketingId,marketing,authId,auth,gate,clock,moved);
        var assetScope=new AssetReadScope(scope.company(),scope.outgoing(),permit.store().organization(),permit.store().mappingRevision(),
                scope.assignmentVersion(),scope.archiveVersion(),scope.cutDigest(),"CUSTOMER_OPEN_INQUIRY_ORIGINAL_ASSET_V1");
        var first=readOpenAssets(assetScope,receipts);
        if (first==null || first.isEmpty()) throw unavailable();
        live(permit,marketingId,marketing,authId,auth,gate,clock,moved);
        var latest=readOpenAssets(assetScope,receipts);
        if (!first.equals(latest)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var items=first.stream().map(item->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(department,item.id(),customerId,customer),item.version()))
                .sorted(java.util.Comparator.comparing(com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
        verifyAssetReadPermit(department,permit,authId,auth,clock,moved);
        return HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryAssetProof(request,items,customerId,customer);
    }

    /** 分离首看目的：必须是同案管理员登记和 Auth 只读短证，不接受审核票或客户正文。 */
    MarketingHandoffFirstView.Proof previewParticipantOpenAssets(MarketingHandoffFirstView.Offer offer,
            MarketingHandoffFirstView.Permit permit,MarketingHandoffFirstView.Trust trust,PrivateKey customer,
            FirstViewGate gate,Clock clock,CustomerInquiryCommandReceiptStore receipts) {
        if (trust==null || customer==null || gate==null || clock==null || receipts==null) throw unavailable();
        var scope=MarketingHandoffFirstView.verify(offer,permit,trust,clock.instant());
        var source=new AssetReadScope(scope.company(),scope.outgoing(),scope.originalStore(),scope.storeMapping(),
                scope.assignmentVersion(),scope.archiveVersion(),scope.digest(),"CUSTOMER_HANDOFF_PARTICIPANT_FIRST_VIEW_ASSET_V1");
        firstViewLive(offer,permit,trust,gate,clock);
        var first=readOpenAssets(source,receipts);
        if (first==null) throw unavailable();
        firstViewLive(offer,permit,trust,gate,clock);
        var latest=readOpenAssets(source,receipts);
        if (!first.equals(latest)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var items=latest.stream().map(item->new ListingDraftItemsEvidence.Item(
                MarketingHandoffFirstView.opaque(scope,item.id(),trust.customer().id(),customer),item.version()))
                .sorted(java.util.Comparator.comparing(ListingDraftItemsEvidence.Item::opaqueRef)).toList();
        // 零项只证明这个咨询子切片为空；只返回匿名号和版本，其他来源仍然未知。
        var now=clock.instant();
        var proof=MarketingHandoffFirstView.prove(offer,permit,items,trust,now,customer);
        return MarketingHandoffFirstView.verifyProof(offer,permit,proof,trust,clock.instant());
    }

    private static void firstViewLive(MarketingHandoffFirstView.Offer offer,MarketingHandoffFirstView.Permit permit,
            MarketingHandoffFirstView.Trust trust,FirstViewGate gate,Clock clock) {
        MarketingHandoffFirstView.verify(offer,permit,trust,clock.instant());
        var challenge=UUID.randomUUID();
        final MarketingHandoffFirstView.LivePair proofs;
        try { proofs=gate.confirm(challenge); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException failed) { throw unavailable(); }
        MarketingHandoffFirstView.verifyLive(permit,challenge,proofs,trust,clock.instant());
    }

    @FunctionalInterface interface FirstViewGate { MarketingHandoffFirstView.LivePair confirm(UUID challenge); }

    private static void verifyAssetReadPermit(HandoffFinalizeCaseEvidence.DepartmentProof department,
            HandoffFinalizeCaseEvidence.ReadPermit permit,String authId,PublicKey auth,Clock clock,boolean moved) {
        if (moved) HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetReadPermit(department,permit,authId,auth,clock.instant());
        else HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
    }

    private List<AssetItem> readOpenAssets(AssetReadScope scope,CustomerInquiryCommandReceiptStore receipts) {
        try {
            return transaction.execute(tx->{
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) return null;
                var rows=jdbc.query("""
                        SELECT i.id,i.customer_id,i.listing_id,i.checked_listing_version,i.status,i.inquiry_channel,i.inquiry_content,
                            o.company_id AS inquiry_company,o.business_date,o.command_digest,o.command_id,o.verified_at_epoch,
                            a.company_id AS asset_company,a.store_org_id AS asset_store,a.initial_identity_revision,
                            a.created_ms,a.ingress_binding_sha256,a.signed_scope_sha256,r.request_id AS receipt_id,r.request_hash,
                            CASE WHEN i.owner_user_id=o.actor_user_id AND i.broker_id=o.broker_id AND i.broker_id>0
                                AND i.listing_id=o.listing_id AND i.checked_listing_version=o.listing_version
                                AND i.validation_state='CONFIRMED' AND c.profile_type='CUSTOMER' AND c.deleted=0
                                AND c.owner_user_id=i.owner_user_id AND c.broker_id=i.broker_id
                                AND a.profile_type='CUSTOMER' AND a.initial_owner_user_id=i.owner_user_id
                                AND a.initial_broker_id=i.broker_id THEN 1 ELSE 0 END AS exact_basis
                        FROM customer_listing_inquiry i
                        LEFT JOIN customer_inquiry_day_store_origin o ON o.inquiry_id=i.id
                        LEFT JOIN customer_profile c ON c.id=i.customer_id
                        LEFT JOIN customer_profile_original_store a ON a.profile_id=c.id
                        LEFT JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.actor_user_id=i.owner_user_id
                            AND r.operation='customer.inquiry.create' AND r.request_id=o.command_id AND r.status='COMPLETED'
                        WHERE i.deleted=0 AND (i.status IS NULL OR i.status<>'CLOSED')
                            AND (i.owner_user_id=? OR o.actor_user_id=? OR a.initial_owner_user_id=? OR i.owner_user_id IS NULL)
                        ORDER BY i.id LIMIT 65
                        """,(r,n)->{
                    long inquiry=r.getLong("id"), profile=r.getLong("customer_id"), listing=r.getLong("listing_id");
                    long company=r.getLong("asset_company"), store=r.getLong("asset_store"), created=r.getLong("created_ms");
                    long originalRevision=r.getLong("initial_identity_revision");
                    var phase=r.getString("status"); var businessDate=r.getObject("business_date",java.time.LocalDate.class);
                    var version=r.getString("checked_listing_version"); var command=r.getString("command_id");
                    var origin=r.getString("command_digest"); var ingress=r.getString("ingress_binding_sha256");
                    var signedScope=r.getString("signed_scope_sha256"); var persisted=r.getBytes("request_hash");
                    // 客户资产店来自真实首接；即使操作店或业绩日门店不同，也不能代替客户原店。
                    if (!r.getBoolean("exact_basis") || inquiry<=0 || profile<=0 || listing<=0 || company!=scope.company()
                            || company!=r.getLong("inquiry_company") || store<=0 || created<=0 || originalRevision<0
                            || created/1000>r.getLong("verified_at_epoch") || businessDate==null
                            || !("OPEN".equals(phase) || "FOLLOWING".equals(phase))
                            || version==null || !version.matches("0|[1-9][0-9]{0,18}") || command==null
                            || !command.equals(r.getString("receipt_id")) || !digest(origin) || !digest(ingress) || !digest(signedScope)
                            || persisted==null || persisted.length!=32 || !origin.equals(java.util.HexFormat.of().formatHex(persisted))) {
                        return new AssetCandidate(false,0,null);
                    }
                    // 按真实创建命令重算：换客户但沿用旧咨询摘要，不得被归入任何原资产门店。
                    var commandBody=new com.bkanent.customer.model.CustomerInquiryCreateRequest(listing,
                            r.getString("inquiry_channel"),r.getString("inquiry_content"),command);
                    if (!java.security.MessageDigest.isEqual(persisted,receipts.requestHash(profile,commandBody)))
                        return new AssetCandidate(false,0,null);
                    String exact=AuthzCanonicalHash.bodyHash((scope.domain()+"\n"+scope.cutDigest()+"\n"
                            +scope.assignmentVersion()+"\n"+scope.archiveVersion()+"\n"+scope.mappingRevision()+"\n"
                            +inquiry+"\n"+profile+"\n"+listing+"\n"+version+"\n"+phase+"\n"+businessDate+"\n"+origin+"\n"
                            +company+"\n"+store+"\n"+originalRevision+"\n"+ingress+"\n"+signedScope).getBytes(StandardCharsets.US_ASCII));
                    return new AssetCandidate(true,store,new AssetItem(inquiry,exact));
                },scope.outgoing(),scope.outgoing(),scope.outgoing());
                if (rows.size()>64) return null;
                var seen=new java.util.HashSet<Long>(); var exact=new ArrayList<AssetItem>();
                // 未证旧项先经过完整候选扫描；拒绝而不是把来源缺失或截断说成零项。
                for (var row:rows) {
                    if (!row.exact() || !seen.add(row.item().id())) return null;
                    if (row.store()==scope.store()) exact.add(row.item());
                }
                return List.copyOf(exact);
            });
        } catch (DataAccessException | TransactionException invalid) { throw unavailable(); }
    }

    /** HR 只读子集专用原件读取。沿用已在外层建立的真实同库快照，不借旧用户目的或新起事务。 */
    static List<HrAssetItem> readHrOpenAssets(JdbcTemplate jdbc,long company,long actor,long originalStore,String caseDigest,
            CustomerInquiryCommandReceiptStore receipts,boolean mysql) {
        return readHrAssets(jdbc,company,actor,originalStore,caseDigest,receipts,false,false,mysql,null);
    }
    static List<HrAssetItem> readUsingProvenLifecycle(JdbcTemplate jdbc,long company,long actor,long originalStore,String caseDigest,
            CustomerInquiryCommandReceiptStore receipts,boolean writing,boolean mysql) {
        return readHrAssets(jdbc,company,actor,originalStore,caseDigest,receipts,writing,true,mysql,null);
    }
    static List<HrAssetItem> readUsingProvenLifecycle(JdbcTemplate jdbc,long company,long actor,long originalStore,String caseDigest,
            CustomerInquiryCommandReceiptStore receipts,boolean writing,boolean mysql,java.util.Set<Long> exactCurrent) {
        return readHrAssets(jdbc,company,actor,originalStore,caseDigest,receipts,writing,true,mysql,exactCurrent);
    }
    private static List<HrAssetItem> readHrAssets(JdbcTemplate jdbc,long company,long actor,long originalStore,String caseDigest,
            CustomerInquiryCommandReceiptStore receipts,boolean writing,boolean excludeTerminal,boolean mysql,java.util.Set<Long> exactCurrent) {
        if (company<1 || actor<1 || originalStore<1 || !digest(caseDigest) || receipts==null
                || !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()==writing
                || (!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(
                    org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    && (writing||!com.bkanent.common.authz.HrHandoffReadSnapshot.isActiveReadOnly(jdbc)))
                || !org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))
            throw unavailable();
        // 只有更强的同事务寿命查验保证逐项核真实收尾后，才允许不走活跃内容解码。
        String terminal=excludeTerminal?(mysql?" AND (i.status IS NULL OR CAST(i.status AS BINARY)<>CAST('CLOSED' AS BINARY)) ":" AND (i.status IS NULL OR i.status<>'CLOSED') "):"";
        if(exactCurrent!=null&&exactCurrent.isEmpty())return List.of();
        var args=new ArrayList<Object>(List.of(actor,actor,actor,actor));
        if(excludeTerminal)args.add(originalStore);
        String only=exactCurrent==null?"":" AND i.id IN ("+String.join(",",java.util.Collections.nCopies(exactCurrent.size(),"?"))+") ";
        if(exactCurrent!=null)args.addAll(exactCurrent);
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT i.id,i.customer_id,i.listing_id,i.owner_user_id,i.broker_id,i.deleted,i.status,i.validation_state,
                    i.checked_listing_version,i.inquiry_channel,i.inquiry_content,i.updated_at,i.checked_at,i.verification_generation,
                    o.company_id AS inquiry_company,o.actor_user_id AS inquiry_actor,o.broker_id AS inquiry_broker,o.listing_id AS inquiry_listing,
                    o.listing_version AS inquiry_version,o.business_date,o.command_digest,o.command_id,o.verified_at_epoch,
                    o.current_store_org_id,o.attributed_store_org_id,o.operation_digest,o.ingress_body_hash,o.receipt_digest,
                    p.profile_type,p.owner_user_id AS profile_owner,p.broker_id AS profile_broker,p.deleted AS profile_deleted,
                    p.identity_revision AS profile_revision,a.profile_type AS origin_type,a.company_id AS asset_company,a.store_org_id AS asset_store,
                    a.initial_owner_user_id,a.initial_broker_id,a.initial_identity_revision,a.created_ms,a.ingress_binding_sha256,a.signed_scope_sha256,
                    r.operation,r.status AS receipt_status,r.request_id AS receipt_id,r.request_hash
                FROM customer_listing_inquiry i
                LEFT JOIN customer_inquiry_day_store_origin o ON o.inquiry_id=i.id
                LEFT JOIN customer_profile p ON p.id=i.customer_id
                LEFT JOIN customer_profile_original_store a ON a.profile_id=i.customer_id
                LEFT JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.actor_user_id=%s
                    AND r.operation='customer.inquiry.create' AND r.request_id=o.command_id AND r.status='COMPLETED'
                WHERE (i.deleted IS NULL OR i.deleted<>1)
                  AND (i.owner_user_id=? OR o.actor_user_id=? OR p.owner_user_id=? OR a.initial_owner_user_id=?
                    OR i.owner_user_id IS NULL OR i.owner_user_id<=0)
                """.formatted(exactCurrent==null?"i.owner_user_id":"o.actor_user_id")+terminal+(excludeTerminal?" AND (a.store_org_id IS NULL OR a.store_org_id=?) ":"")+only+" ORDER BY i.id /* HR_PAGE */"
                ,(r,n)->{
            long inquiry=r.getLong("id"),profile=r.getLong("customer_id"),listing=r.getLong("listing_id"),broker=r.getLong("broker_id");
            long created=r.getLong("created_ms"),verified=r.getLong("verified_at_epoch");
            var revision=r.getObject("profile_revision",Long.class); var initial=r.getObject("initial_identity_revision",Long.class);
            var phase=r.getString("status"); var date=r.getObject("business_date",java.time.LocalDate.class);
            var version=r.getString("checked_listing_version"); var command=r.getString("command_id");
            var origin=r.getString("command_digest"); var ingress=r.getString("ingress_binding_sha256"); var scope=r.getString("signed_scope_sha256");
            var request=r.getBytes("request_hash");
            // 办理实店及业绩日店只是原咨询正本字段，不能充当客户资产原店。
            if (inquiry<1 || profile<1 || listing<1 || broker<1 || r.getLong("owner_user_id")!=actor
                    || !Integer.valueOf(0).equals(r.getObject("deleted",Integer.class)) || !Integer.valueOf(0).equals(r.getObject("profile_deleted",Integer.class))
                    || r.getLong("inquiry_company")!=company || r.getLong("asset_company")!=company || r.getLong("asset_store")!=originalStore
                    || r.getLong("profile_owner")!=actor || r.getLong("profile_broker")!=broker
                    || (exactCurrent==null?r.getLong("inquiry_actor")!=actor || r.getLong("initial_owner_user_id")!=actor
                            || r.getLong("inquiry_broker")!=broker || r.getLong("initial_broker_id")!=broker
                            :!exactCurrent.contains(inquiry)||r.getLong("inquiry_actor")<1||r.getLong("inquiry_broker")<1)
                    || r.getLong("inquiry_listing")!=listing || !"CUSTOMER".equals(r.getString("profile_type")) || !"CUSTOMER".equals(r.getString("origin_type"))
                    || initial==null || initial<0 || revision==null || revision<initial || created<1 || verified<1 || created/1000>verified || date==null
                    || r.getLong("current_store_org_id")<1 || r.getLong("attributed_store_org_id")<1
                    || !digest(ingress) || !digest(scope) || !digest(origin) || !digest(r.getString("operation_digest"))
                    || !digest(r.getString("ingress_body_hash")) || !digest(r.getString("receipt_digest"))
                    || !"customer.inquiry.create".equals(r.getString("operation")) || !"COMPLETED".equals(r.getString("receipt_status"))
                    || command==null || !command.equals(r.getString("receipt_id")) || request==null || request.length!=32
                    || !origin.equals(java.util.HexFormat.of().formatHex(request))
                    || !("OPEN".equals(phase) || "FOLLOWING".equals(phase) || "CLOSED".equals(phase))) return HrAssetRow.unknown();
            var body=new com.bkanent.customer.model.CustomerInquiryCreateRequest(listing,
                    r.getString("inquiry_channel"),r.getString("inquiry_content"),command);
            if (!java.security.MessageDigest.isEqual(request,receipts.requestHash(profile,body))) return HrAssetRow.unknown();
            // 这里只描述当前状态，不证明 CLOSED 的正式收尾；W 的独立业务证据未接入。
            if ("CLOSED".equals(phase)) return new HrAssetRow(inquiry,null);
            var generation=r.getObject("verification_generation",Long.class);
            if (!"CONFIRMED".equals(r.getString("validation_state")) || version==null || !version.matches("0|[1-9][0-9]{0,18}")
                    || !version.equals(r.getString("inquiry_version")) || generation==null || generation<0) return HrAssetRow.unknown();
            var commitment=AuthzCanonicalHash.bodyHash(String.join("\n","hr-original-inquiry-asset-cut:v1",caseDigest,Long.toString(inquiry),
                    Long.toString(profile),Long.toString(listing),Long.toString(broker),version,phase,date.toString(),origin,
                    Long.toString(company),Long.toString(originalStore),Long.toString(initial),ingress,scope,
                    r.getString("operation_digest"),r.getString("ingress_body_hash"),r.getString("receipt_digest"),Long.toString(generation),
                    String.valueOf(r.getString("updated_at")),String.valueOf(r.getString("checked_at"))).getBytes(StandardCharsets.US_ASCII));
            return new HrAssetRow(inquiry,new HrAssetItem(inquiry,commitment));
        },args.toArray());
        if(exactCurrent!=null&&rows.size()!=exactCurrent.size()) return null;
        var distinct=new java.util.HashSet<Long>(); var result=new ArrayList<HrAssetItem>();
        // 无来源或碰到不能解释的项，绝不把它排除以营造“空”。
        for (var row:rows) {
            if (row.id()<1 || !distinct.add(row.id())) return null;
            if (row.item()!=null) result.add(row.item());
        }
        return List.copyOf(result);
    }
    record HrAssetItem(long id,String version) { }
    private record HrAssetRow(long id,HrAssetItem item) {
        static HrAssetRow unknown() { return new HrAssetRow(0,null); }
    }

    private static boolean digest(String value) { return value!=null && value.matches("[0-9a-f]{64}"); }
    private record AssetReadScope(long company,long outgoing,long store,long mappingRevision,long assignmentVersion,long archiveVersion,
                                  String cutDigest,String domain) { }
    private record AssetItem(long id,String version) { }
    private record AssetCandidate(boolean exact,long store,AssetItem item) { }

    private java.util.List<CustomerInquiryHandoffFacts.Item> readOpenItems(HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        try {
            return transaction.execute(status->{
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) return null;
                var store=permit.store();
                var broker=findOriginalBroker(scope,store,true);
                if (broker==null) return null;
                var snapshot=facts.inspect(new CustomerInquiryHandoffFacts.StoreScope(scope.company(),store.organization(),
                        store.business(),scope.outgoing(),broker));
                if (snapshot.blocked() || snapshot.items().stream().anyMatch(item->item.mappingRevision()!=store.mappingRevision()
                        || item.originDigest()==null)) return null;
                return snapshot.items();
            });
        } catch (DataAccessException | TransactionException invalid) { throw unavailable(); }
    }

    private static String itemVersion(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.FrozenStore store,
            CustomerInquiryHandoffFacts.Item item) {
        return AuthzCanonicalHash.bodyHash((scope.cutDigest()+"\n"+store.mappingRevision()+"\n"+item.inquiryId()+"\n"
                +item.listingId()+"\n"+item.lastVerifiedListingVersion()+"\n"+item.phase()+"\n"
                +item.businessDate()+"\n"+item.originDigest()).getBytes(StandardCharsets.US_ASCII));
    }

    private String project(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            String marketingId,PublicKey marketing,String authId,PublicKey auth,Gate gate,Clock clock,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection selected) {
        if (marketing==null || auth==null || marketing.equals(auth) || gate==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        var digest=snapshotDigest(scope,permit,selected);
        if (digest==null) throw unavailable();
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        // 单项在域内再读一次当前所有者与确切原版；跨库没有原子锁，变动就拒。
        if (selected!=null && !digest.equals(snapshotDigest(scope,permit,selected))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        return digest;
    }

    private String snapshotDigest(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection selected) {
        try {
            return transaction.execute(status -> {
                // 与真实写账分开；即使调用方当前有写会话，仍要求这条连接在数据库侧只读。
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) return null;
                var store=permit.store();
                // 已离岗不能借原身份；从原本域真实冻结记录定位唯一经纪号。无定位证据不签空。
                var broker=findOriginalBroker(scope,store,false);
                if (broker==null) return null;
                var snapshot=facts.inspect(new CustomerInquiryHandoffFacts.StoreScope(scope.company(),store.organization(),
                        store.business(),scope.outgoing(),broker));
                if (snapshot.blocked() || snapshot.items().isEmpty()) return null;
                if (selected!=null) {
                    var exact=snapshot.items().stream().filter(item -> item.inquiryId()==selected.inquiry()).toList();
                    if (exact.size()!=1) return null;
                    var item=exact.get(0);
                    if (item.mappingRevision()!=store.mappingRevision() || item.listingId()!=selected.listing()
                            || !item.lastVerifiedListingVersion().equals(selected.listingVersion())
                            || !item.phase().equals(selected.phase()) || !item.businessDate().toString().equals(selected.businessDate())
                            || !item.originDigest().equals(selected.commandDigest())) return null;
                    // 版本摘要与本次短票无关；任一原项或来源版变动都不能继续被证明。
                    return itemVersion(scope,store,item);
                }
                var rows=new ArrayList<String>();
                for (var item:snapshot.items()) {
                    // 同数字被重新绑定时，不能将另一映射版里的工作混入当前案。
                    if (item.mappingRevision()!=store.mappingRevision() || item.originDigest()==null) return null;
                    rows.add(item.inquiryId()+":"+item.listingId()+":"+item.lastVerifiedListingVersion()+":"+item.phase()
                            +":"+item.businessDate()+":"+item.originDigest());
                }
                return archiveDigest(permit.nonce(),rows);
            });
        } catch (DataAccessException | TransactionException e) {
            throw unavailable();
        }
    }

    private Long findOriginalBroker(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.FrozenStore store,
            boolean requireDate) {
        var brokers=jdbc.query("""
                        SELECT o.broker_id FROM customer_inquiry_day_store_origin o
                        JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.owner_user_id=o.actor_user_id
                            AND i.broker_id=o.broker_id AND i.listing_id=o.listing_id
                        JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.actor_user_id=i.owner_user_id
                            AND r.operation='customer.inquiry.create' AND r.status='COMPLETED'
                            AND BINARY r.request_id=BINARY o.command_id AND LOWER(HEX(r.request_hash))=o.command_digest
                        WHERE o.actor_user_id=? AND o.company_id=? AND o.attributed_store_org_id=?
                            AND o.attributed_store_business_id=? AND o.attributed_mapping_version=?
                            AND o.attributed_membership_id=? AND (?=FALSE OR o.business_date=?)
                        ORDER BY o.inquiry_id LIMIT 65
                        """,(r,n)->new Anchor(r.getLong(1)),scope.outgoing(),scope.company(),store.organization(),
                        store.business(),store.mappingRevision(),store.originMembership(),requireDate,java.sql.Date.valueOf(store.businessDate()));
        if (brokers.isEmpty() || brokers.size()>64 || brokers.get(0).broker()<=0 || brokers.stream().distinct().count()!=1) return null;
        return brokers.get(0).broker();
    }

    static String archiveDigest(UUID authorizedReadNonce,List<String> rows) {
        // 每份短票的随机挑战作为盐，防止用该摘要关联其他归档或猜测单项编号。
        return AuthzCanonicalHash.bodyHash((authorizedReadNonce+"\n"+String.join("\n", rows.stream().sorted().toList()))
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static void live(HandoffFinalizeCaseEvidence.ReadPermit permit,String marketingId,PublicKey marketing,
            String authId,PublicKey auth,Gate gate,Clock clock) {
        live(permit,marketingId,marketing,authId,auth,gate,clock,false);
    }

    private static void live(HandoffFinalizeCaseEvidence.ReadPermit permit,String marketingId,PublicKey marketing,
            String authId,PublicKey auth,Gate gate,Clock clock,boolean moved) {
        var challenge=UUID.randomUUID();
        final Live proofs;
        try { proofs=gate.confirm(challenge); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException invalid) { throw unavailable(); }
        if (proofs==null) throw unavailable();
        var at=clock.instant();
        if (moved) {
            // 两个活票都须使用调店资产只读签名，不能混用旧离职票。
            HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetLiveMarketing(permit,challenge,proofs.marketing(),at,marketingId,marketing);
            HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetLiveAuth(permit,challenge,proofs.auth(),at,authId,auth);
        } else {
            HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(permit,challenge,proofs.marketing(),at,marketingId,marketing);
            HandoffFinalizeCaseEvidence.verifyCustomerLiveAuth(permit,challenge,proofs.auth(),at,authId,auth);
        }
    }

    @FunctionalInterface
    interface Gate { Live confirm(UUID challenge); }
    record Live(HandoffFinalizeCaseEvidence.LiveCheck marketing,HandoffFinalizeCaseEvidence.LiveCheck auth) { }
    private record Anchor(long broker) { }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
