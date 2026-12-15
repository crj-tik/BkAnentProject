package com.bkanent.marketing.handoff;

import static com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.ListingHandoffTransferRequest.Batch;
import com.bkanent.common.authz.ListingHandoffTransferRequest.Selection;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import java.util.HexFormat;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.Ref;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.ReviewEvidence;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 只读办结前诊断，不注册入口、不产生可用于办结的票据。 */
final class MarketingHandoffReceiptAudit {
    private static final int LIMIT = 2000;
    private static final String COLUMNS = """
            assignment_version,duty_version,receiver_id,item_digest,issued_by,issued_at,expires_at,revoked_at,
            request_key,receipt_ref,received_at
            """;
    private static final String SCOPE = " WHERE assignment_ref=? AND department_id=? AND cut_version=? LIMIT ?";
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MarketingHandoffJointArchive archive;
    private final MarketingHandoffScope gate;
    private final TransactionTemplate snapshot;
    private final TransactionTemplate fresh;

    MarketingHandoffReceiptAudit(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.clock = Objects.requireNonNull(clock);
        this.archive = new MarketingHandoffJointArchive(jdbc, clock);
        this.gate = new MarketingHandoffScope(new MarketingHandoffEvidenceLedger(jdbc, clock));
        var transactions = new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        snapshot = readOnly(transactions, TransactionDefinition.ISOLATION_SERIALIZABLE);
        fresh = readOnly(transactions, TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    MarketingHandoffIntegrity.Review inspectBeforeFinalize(long outgoing, Ref ref) {
        try {
            if (ref == null || ref.department() != MarketingHandoffScope.department()) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            var initial = Objects.requireNonNull(fresh.execute(tx -> gate.authorizeFinalize(outgoing)));
            var seen = Objects.requireNonNull(snapshot.execute(tx -> {
                var now = gate.authorizeFinalize(outgoing);
                if (!initial.equals(now)) throw conflict();
                var checked = archive.reviewEvidenceForFinalize(outgoing, ref, now);
                var rows = readLedger(ref, List.of());
                evaluate(checked, rows);
                return new Inspection(rows, checked);
            }));
            // 第二份独立快照同时核对源、归档版本及签收，撤岗和漂移不能复用此前结果。
            return Objects.requireNonNull(snapshot.execute(tx -> {
                var now = gate.authorizeFinalize(outgoing);
                if (!initial.equals(now)) throw conflict();
                var checked = archive.reviewEvidenceForFinalize(outgoing, ref, now);
                var rows = readLedger(ref, List.of());
                if (!seen.rows().equals(rows) || !seen.evidence().frozen().equals(checked.frozen())
                        || !seen.evidence().supportedReceiptRefs().equals(checked.supportedReceiptRefs())) throw conflict();
                return evaluate(checked, rows).closureBlocker();
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    /** 当前原案的来源板。只读已授权精确事项和缺签差集，绝不把未知读成空。 */
    SourceBoard inspectCaseSources(long outgoing,Ref ref,MaterialReference hide) {
        return inspectSourceSample(outgoing,ref,hide).board();
    }

    List<ExternalJoin> exactExternalUnknownForDedup(long outgoing,Ref ref,MaterialReference hide) {
        return inspectSourceSample(outgoing,ref,hide).externalUnknown();
    }

    private SourceSample inspectSourceSample(long outgoing,Ref ref,MaterialReference hide) {
        if (ref==null || hide==null || ref.department()!=MarketingHandoffScope.department()
                || !"marketing-content-service".equals(AuthzRequestScope.requireCurrent().context().audience())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        try {
            var initial=Objects.requireNonNull(fresh.execute(tx->gate.authorizeFinalize(outgoing)));
            var first=Objects.requireNonNull(snapshot.execute(tx->materialBoard(outgoing,ref,initial,hide)));
            var checked=Objects.requireNonNull(snapshot.execute(tx->materialBoard(outgoing,ref,initial,hide)));
            if (!first.equals(checked)) throw conflict();
            return checked;
        } catch (DataAccessException | TransactionException failed) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private SourceSample materialBoard(long outgoing,Ref ref,MarketingHandoffScope.Scope initial,MaterialReference hide) {
        var scope=gate.authorizeFinalize(outgoing);
        if (!scope.equals(initial)) throw conflict();
        var frozen=archive.currentFinalizeCut(outgoing,ref,scope);
        var review=archive.reviewEvidenceForFinalize(outgoing,ref,scope);
        var ledger=readLedger(ref,List.of());
        var audited=auditRows(review,ledger);
        var versions=new HashMap<String,String>();
        for (var item:review.frozen().items()) {
            if (versions.putIfAbsent(item.ref(),item.version())!=null) throw conflict();
        }
        var materials=frozen.payload().materials();
        var sources=new ArrayList<SourceItems>();
        for (var kind:List.of("ORIGINAL","DERIVATIVE","EXTERNAL_UPLOAD")) {
            // 未用也要进入。只筛本人私有且未发布范围，不能借这个范围声称共享/发布素材全量已证。
            var exact=materials.stream().filter(x->x.kind().equals(kind) && x.privateForReceipt()).toList();
            if (!review.frozen().completeMaterialLibrary() || !review.rechecked().completeMaterialLibrary()
                    || !exact.stream().allMatch(x->review.supportedReceiptRefs().contains(x.ref()) && versions.containsKey(x.ref()))) {
                sources.add(new SourceItems("PRIVATE_"+kind,SourceCoverage.UNPROVEN,List.of(),List.of()));
                continue;
            }
            var items=exact.stream().map(x->{
                var raw=x.ref();
                return new SourceItem(hide.opaque("REF",raw),hide.opaque("VERSION",raw+"\n"+versions.get(raw)),
                        audited.validRefs().contains(raw));
            }).sorted(java.util.Comparator.comparing(SourceItem::opaqueRef)).toList();
            sources.add(new SourceItems("PRIVATE_"+kind,items.isEmpty()?SourceCoverage.PROVEN_EMPTY:SourceCoverage.EXACT_ITEMS,
                    items,items.stream().filter(x->!x.received()).map(SourceItem::opaqueRef).toList()));
        }
        sources.add(tradeDraftSource(frozen, scope, versions, review, audited.validRefs(), hide));
        var workflowRows=frozen.payload().workflowSaves().stream()
                .map(saved->"WORKFLOW_DRAFT:"+saved.outcome().content())
                // 在审或已批准另属业务；仅列本原案当前可签、同版的草稿。
                .filter(raw->review.supportedReceiptRefs().contains(raw) && versions.containsKey(raw))
                .map(raw->new SourceItem(hide.opaque("REF",raw),hide.opaque("VERSION",raw+"\n"+versions.get(raw)),
                        audited.validRefs().contains(raw)))
                .sorted(java.util.Comparator.comparing(SourceItem::opaqueRef)).toList();
        var owner=scope.pair().subject();
        var covered=com.bkanent.marketing.draft.MarketingSaveLineageReader.readReceivableCoverage(jdbc,
                new com.fasterxml.jackson.databind.ObjectMapper(),owner.outgoing(),owner.company(),ref.department(),500);
        var exact=frozen.payload().workflowSaves().stream()
                .filter(row->review.supportedReceiptRefs().contains("WORKFLOW_DRAFT:"+row.outcome().content())).toList();
        boolean complete=!covered.blocked() && covered.proven().size()==exact.size()
                && new java.util.HashSet<>(covered.proven()).equals(new java.util.HashSet<>(exact));
        sources.add(new SourceItems("MARKETING_WORKFLOW_DRAFTS",!complete?SourceCoverage.UNPROVEN
                :workflowRows.isEmpty()?SourceCoverage.PROVEN_EMPTY:SourceCoverage.EXACT_ITEMS,workflowRows,
                workflowRows.stream().filter(item->!item.received()).map(SourceItem::opaqueRef).toList()));
        var pending=MarketingPendingReviewReceiptSource.read(jdbc,ref,scope.pair(),clock.instant());
        var pendingReceipts=readPendingReviewReceipts(ref);
        long assigner=pendingReceipts.isEmpty()?0:gate.assignmentAdministrator(scope);
        var pendingRows=pending.items().stream().map(item->new SourceItem(item.opaqueRef(),item.version(),
                pendingReceipts.stream().anyMatch(row->validPendingReceipt(row,item,review,assigner))))
                .sorted(java.util.Comparator.comparing(SourceItem::opaqueRef)).toList();
        sources.add(new SourceItems("MARKETING_PENDING_REVIEW",pending.blocked()?SourceCoverage.UNPROVEN
                :pendingRows.isEmpty()?SourceCoverage.PROVEN_EMPTY:SourceCoverage.EXACT_ITEMS,pendingRows,
                pendingRows.stream().filter(item->!item.received()).map(SourceItem::opaqueRef).toList()));
        sources.add(siteLossSource(frozen, versions, review, audited.validRefs(), hide));
        var external=externalSources(frozen,scope,versions,review,audited.validRefs(),hide);
        sources.addAll(external.sources());
        // 尚无同案各源完整可枚举清单的义务，仍明确是未证；摘要或旧版物料签收不能冒充列表。
        for (var unknown:List.of("PUBLISHED_OR_SHARED_MATERIAL","MARKETING_PUBLICATION_AND_RIGHTS",
                "LISTING_OPEN_WORK",com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_KIND,
                "CUSTOMER_OPEN_WORK","AGENT_RECOVERY")) {
            sources.add(new SourceItems(unknown,SourceCoverage.UNPROVEN,List.of(),List.of()));
        }
        gate.recheck(scope);
        var allRows=new ArrayList<>(ledger);
        allRows.addAll(pendingReceipts);
        return new SourceSample(frozen.digest(),List.copyOf(allRows),new SourceBoard("INCOMPLETE_INVENTORY",List.copyOf(sources)),external.unknown());
    }

    private ExternalSources externalSources(MarketingHandoffJointArchive.Snapshot frozen,MarketingHandoffScope.Scope scope,
            Map<String,String> versions,ReviewEvidence review,Set<String> received,MaterialReference hide) {
        var subject=scope.pair().subject();
        var exact=MarketingExternalScopeSource.read(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),subject.company(),
                frozen.ref().department(),subject.outgoing(),subject.receiver(),clock.instant(),frozen.payload().externalResolution());
        var result=new ArrayList<SourceItems>();
        var unknown=new ArrayList<ExternalJoin>();
        for (var state:MarketingHandoffExternalResolution.State.values()) {
            var items=new ArrayList<SourceItem>();
            boolean unproven=!exact.complete();
            for (var work:exact.items()) {
                if(work.item().state()!=state) continue;
                var raw=MarketingHandoffReviewItems.externalReference(work.item());
                String version=versions.get(raw);
                if(version==null) { unproven=true; continue; }
                // 待新确认没有收讫合同，不继承原待核 ACK 或发布权限；原待核还要求现指定人的真实原渠道版。
                boolean valid=state==MarketingHandoffExternalResolution.State.NEEDS_RESULT_VERIFICATION
                        && work.currentManager() && review.supportedReceiptRefs().contains(raw) && received.contains(raw);
                items.add(new SourceItem(hide.opaque("REF",raw),hide.opaque("VERSION",raw+"\n"+version),valid));
                if (state==MarketingHandoffExternalResolution.State.NEEDS_RESULT_VERIFICATION)
                    unknown.add(new ExternalJoin(work.item().attemptId(),work.receipt()));
            }
            items.sort(java.util.Comparator.comparing(SourceItem::opaqueRef));
            result.add(new SourceItems("MARKETING_EXTERNAL_"+state.name(),unproven?SourceCoverage.UNPROVEN
                    :items.isEmpty()?SourceCoverage.PROVEN_EMPTY:SourceCoverage.EXACT_ITEMS,List.copyOf(items),
                    items.stream().filter(item->!item.received()).map(SourceItem::opaqueRef).toList()));
        }
        return new ExternalSources(List.copyOf(result),List.copyOf(unknown));
    }

    private SourceItems tradeDraftSource(MarketingHandoffJointArchive.Snapshot frozen, MarketingHandoffScope.Scope scope,
            Map<String,String> versions, ReviewEvidence review, Set<String> received, MaterialReference hide) {
        boolean unproven=!TradeMarketingDraftRecoveryService.scopedReceiptSourceInstalled(jdbc);
        var items=new ArrayList<SourceItem>();
        if (!unproven) {
            // 归档中的候选来自原经办整人有界扫描，不能拿按部门过滤后的空集证明无未结。
            for (var draft:frozen.payload().tradeDrafts()) {
                var origin=jdbc.query("""
                        SELECT company_id,department_id FROM marketing_trade_draft_original_scope
                        WHERE draft_id=? AND revision=? AND actor_user_id=? AND content_digest=?
                        """,(row,n)->new DraftOrganization(row.getLong(1),row.getLong(2)),
                        draft.draftId(),draft.revision(),scope.pair().subject().outgoing(),
                        HexFormat.of().parseHex(draft.contentDigest()));
                if (origin.size()!=1 || origin.get(0).company()<1 || origin.get(0).department()<1) {
                    unproven=true;
                    continue;
                }
                var claimed=origin.get(0);
                if (claimed.company()!=scope.pair().subject().company() || claimed.department()!=frozen.ref().department()) continue;
                var raw="TRADE_DRAFT:"+draft.draftId();
                var version=versions.get(raw);
                if (version==null || !review.supportedReceiptRefs().contains(raw)) {
                    unproven=true;
                    continue;
                }
                items.add(new SourceItem(hide.opaque("REF",raw),hide.opaque("VERSION",raw+"\n"+version),received.contains(raw)));
            }
        }
        items.sort(java.util.Comparator.comparing(SourceItem::opaqueRef));
        return new SourceItems("MARKETING_TRADE_DRAFTS",
                unproven?SourceCoverage.UNPROVEN:items.isEmpty()?SourceCoverage.PROVEN_EMPTY:SourceCoverage.EXACT_ITEMS,
                List.copyOf(items),items.stream().filter(item->!item.received()).map(SourceItem::opaqueRef).toList());
    }

    private SourceItems siteLossSource(MarketingHandoffJointArchive.Snapshot frozen, Map<String,String> versions,
            ReviewEvidence review, Set<String> received, MaterialReference hide) {
        var items=new ArrayList<SourceItem>();
        for (var target:frozen.payload().siteLoss()) {
            for (var image:target.affectedImages()) {
                // 联合快照已经按站内真实投递、经办、原部门及用权历史核对；到期仍保留原事件。
                var raw="SITE_LOSS:"+image.loss();
                var version=versions.get(raw);
                if (version==null || !review.supportedReceiptRefs().contains(raw)) throw conflict();
                items.add(new SourceItem(hide.opaque("REF",raw),hide.opaque("VERSION",raw+"\n"+version),
                        received.contains(raw),image.deadline().toEpochMilli(),image.due()));
            }
        }
        items.sort(java.util.Comparator.comparing(SourceItem::opaqueRef));
        // 原站内账只证同范围的确切条目，不证明遗留历史、未记录原范围或其它渠道全量。
        return new SourceItems("MARKETING_RECORDED_SITE_LOSS",SourceCoverage.UNPROVEN,List.copyOf(items),
                items.stream().filter(item->!item.received()).map(SourceItem::opaqueRef).toList());
    }

    private record DraftOrganization(long company,long department) { }

    enum SourceCoverage { PROVEN_EMPTY, EXACT_ITEMS, UNPROVEN }
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record SourceItem(String opaqueRef,String version,boolean received,Long deadlineMs,Boolean due) {
        SourceItem(String opaqueRef,String version,boolean received) { this(opaqueRef,version,received,null,null); }
    }
    record SourceItems(String source,SourceCoverage coverage,List<SourceItem> items,List<String> missingRefs) { }
    record SourceBoard(String status,List<SourceItems> sources) { }
    private record SourceSample(String cutDigest,List<Row> rows,SourceBoard board,List<ExternalJoin> externalUnknown) { }
    record ExternalJoin(String attempt,String receipt) { }
    private record ExternalSources(List<SourceItems> sources,List<ExternalJoin> unknown) { }
    @FunctionalInterface interface MaterialReference { String opaque(String purpose,String internalValue); }

    Result inspect(long outgoing, Ref ref) {
        return inspect(outgoing, ref, List.of(), null, null, null, null);
    }

    Result inspectWithTransfer(Selection selection, RequestBinding original, String credentialDigest,
            MarketingHandoffTransferCheck checker) {
        return inspectTransfers(List.of(selection), null, original, credentialDigest, checker);
    }

    Result inspectWithTransfers(Batch batch, RequestBinding original, String credentialDigest,
            MarketingHandoffTransferCheck checker) {
        return inspectTransfers(batch.selections(), batch, original, credentialDigest, checker);
    }

    private Result inspectTransfers(List<Selection> selections, Batch batch, RequestBinding original,
            String credentialDigest, MarketingHandoffTransferCheck checker) {
        var first = selections.get(0);
        return inspect(first.outgoing(), new Ref(first.assignment(), first.department(), first.archiveVersion()),
                selections, batch, original, credentialDigest, Objects.requireNonNull(checker));
    }

    private Result inspect(long outgoing, Ref ref, List<Selection> selections, Batch batch, RequestBinding original,
            String credentialDigest, MarketingHandoffTransferCheck checker) {
        try {
            // 授权据本次签名和最新指派；绝不接收旧结果、签收列表或客户端自报的全量标记。
            var initial = Objects.requireNonNull(fresh.execute(tx -> authorize(outgoing, ref)));
            // 每项向 Listing 单独取证明，但只对同一签名批次做一次联合复核。
            var transfers = selections.stream().map(selection -> new CheckedTransfer(selection,
                    checker.verify(selection, batch, original, credentialDigest))).toList();
            var decisions = selections.stream().map(Selection::decisionId).toList();
            var seen = Objects.requireNonNull(snapshot.execute(tx -> {
                var scoped = authorize(outgoing, ref);
                if (!initial.equals(scoped)) throw conflict();
                var rows = readLedger(ref, decisions);
                var checked = archive.reviewEvidenceForReceiptAudit(outgoing, ref);
                if (!transfers.isEmpty()) {
                    var supported = new HashSet<>(checked.supportedReceiptRefs());
                    for (var transfer : transfers) {
                        requireSelectedReceipt(outgoing, ref, transfer.selection(), transfer.proof(), rows);
                        if (!supported.add("CASE_WAIT:" + transfer.selection().decisionId())) throw conflict();
                    }
                    checked = new ReviewEvidence(checked.pair(), checked.frozen(), checked.rechecked(), Set.copyOf(supported));
                }
                if (!checked.pair().equals(scoped.pair())) throw conflict();
                evaluate(checked, rows);
                return new Inspection(rows, checked);
            }));
            // 冷读前后若有改派、撤岗、撤权或签收并发写入，旧样本不得充当新的复核。
            archive.requireCurrent(outgoing, ref);
            return Objects.requireNonNull(fresh.execute(tx -> {
                if (!initial.equals(authorize(outgoing, ref)) || !seen.rows().equals(readLedger(ref, decisions))) throw conflict();
                archive.recheckWorkflowReceiptSupport(ref, initial, seen.evidence().supportedReceiptRefs());
                for (var transfer : transfers) {
                    requireSelectedReceipt(outgoing, ref, transfer.selection(), transfer.proof(), seen.rows());
                }
                var result = evaluate(seen.evidence(), seen.rows());
                // 最早到期的证明必须仍然有效，否则整批不返回部分成功。
                var now = clock.instant();
                for (var transfer : transfers) transfer.proof().requireLive(now);
                return result;
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private MarketingHandoffScope.Scope authorize(long outgoing, Ref ref) {
        AuthzRequestScope.requireOperation(AUTHORIZE_PRIVATE_RECEIPT);
        AuthzRequestScope.requireOperation(AUTHORIZE_WORK_RECEIPT);
        var scope = gate.authorize(outgoing);
        if (ref == null || ref.assignment() == null || ref.version() < 1
                || ref.department() != MarketingHandoffScope.department()
                || !ref.assignment().equals(scope.pair().assignment().key().ref())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        return scope;
    }

    private void requireSelectedReceipt(long outgoing, Ref ref, Selection selection,
            MarketingHandoffTransferCheck.Verified transfer, List<Row> rows) {
        // 本次只覆盖已落库的原签收，不把未签许可、其他历史回执算作现行证据。
        if (rows.stream().noneMatch(row -> row.ref().equals("CASE_WAIT:" + selection.decisionId())
                && row.receipt() != null)) throw conflict();
        archive.recheckWaitingCaseForAudit(outgoing, ref, selection.receiver(), selection.decisionId(), transfer);
    }

    private List<Row> readPendingReviewReceipts(Ref ref) {
        var rows=jdbc.query("SELECT work_ref AS subject,"+COLUMNS+" FROM marketing_handoff_work_receipt"
                +SCOPE.replace(" LIMIT"," AND item_kind='PENDING_REVIEW' LIMIT"),
                (rs,n)->row(rs,"PENDING_REVIEW"),ref.assignment().toString(),ref.department(),ref.version(),501);
        if (rows.size()>500) throw conflict();
        return rows.stream().sorted(java.util.Comparator.comparing(Row::ref)).toList();
    }

    private boolean validPendingReceipt(Row row,MarketingPendingReviewReceiptSource.Item item,ReviewEvidence review,long assigner) {
        var pair=review.pair();
        var now=clock.instant();
        // 专项账只匹配现行准确事项；旧回执、别的接手人和 revoked 不能清本项缺签。
        return row.ref().equals("PENDING_REVIEW:"+item.opaqueRef()) && row.digest().equals(item.version())
                && row.assignmentVersion()==pair.assignment().version() && row.dutyVersion()==pair.duty().version()
                && row.receiver()==pair.subject().receiver() && row.issuer()>0 && row.issuer()!=assigner
                && row.issuer()!=pair.subject().receiver() && row.issuer()!=pair.subject().outgoing()
                && row.issuedAt()!=null && !row.issuedAt().isAfter(now)
                && row.expiresAt()!=null && !row.expiresAt().isAfter(item.until())
                && row.issuedAt().isBefore(row.expiresAt()) && now.isBefore(row.expiresAt())
                && row.revokedAt()==null && row.receivedAt()!=null && !row.receivedAt().isAfter(now)
                && !row.receivedAt().isBefore(row.issuedAt()) && row.receivedAt().isBefore(row.expiresAt())
                && row.requestKey()!=null && row.receipt()!=null && canonicalUuid(row.receipt());
    }

    private List<Row> readLedger(Ref ref, List<String> decisions) {
        var args = new Object[] {ref.assignment().toString(), ref.department(), ref.version(), LIMIT + 1};
        var rows = new ArrayList<>(jdbc.query("SELECT image_ref AS subject," + COLUMNS
                + " FROM marketing_handoff_private_receipt" + SCOPE,
                (rs, n) -> row(rs, "PRIVATE_IMAGE"), args));
        // 默认忽略成交待确认历史签收，只读本次明确选择的原终审回执。
        rows.addAll(jdbc.query("SELECT item_kind,work_ref AS subject," + COLUMNS
                + " FROM marketing_handoff_work_receipt" + SCOPE.replace(" LIMIT", " AND item_kind NOT IN ('CASE_WAIT','PENDING_REVIEW') LIMIT"),
                (rs, n) -> row(rs, rs.getString("item_kind")), args));
        for (var decision : decisions) {
            rows.addAll(jdbc.query("SELECT item_kind,work_ref AS subject," + COLUMNS
                    + " FROM marketing_handoff_work_receipt"
                    + SCOPE.replace(" LIMIT", " AND item_kind='CASE_WAIT' AND work_ref=? LIMIT"),
                    (rs, n) -> row(rs, rs.getString("item_kind")), ref.assignment().toString(),
                    ref.department(), ref.version(), decision, 2));
        }
        if (rows.size() > LIMIT) throw conflict();
        return rows.stream().sorted(java.util.Comparator.comparing(Row::ref)).toList();
    }

    private static Row row(ResultSet rs, String kind) throws SQLException {
        if (!List.of("PRIVATE_IMAGE", "TRADE_DRAFT", "WORKFLOW_DRAFT", "SITE_LOSS", "LISTING_MQ", "CASE_MQ", "QUEUE_LOSS", "LISTING_WAIT", "CASE_WAIT", "EXTERNAL_RESULT", "PENDING_REVIEW").contains(kind)) throw conflict();
        return new Row(kind + ":" + rs.getString("subject"), rs.getLong("assignment_version"), rs.getLong("duty_version"),
                rs.getLong("receiver_id"), rs.getString("item_digest"), rs.getLong("issued_by"),
                instant(rs, "issued_at"), instant(rs, "expires_at"), instant(rs, "revoked_at"),
                rs.getString("request_key"), rs.getString("receipt_ref"), instant(rs, "received_at"));
    }

    private Result evaluate(ReviewEvidence checked,List<Row> rows) { return auditRows(checked,rows).result(); }

    private AuditRows auditRows(ReviewEvidence checked, List<Row> rows) {
        var active = checked.pair();
        var frozen = checked.frozen();
        var inventory = checked.rechecked();
        var now = clock.instant();
        if (inventory.completeOpenWork() || frozen.completeOpenWork() || !now.isBefore(inventory.evidenceExpiresAt())
                || now.isBefore(frozen.checkedAt())) throw conflict();
        Map<String, MarketingHandoffIntegrity.Item> expected = new HashMap<>();
        for (var item : frozen.items()) if (expected.putIfAbsent(item.ref(), item) != null) throw conflict();
        var supported = checked.supportedReceiptRefs();
        if (!expected.keySet().containsAll(supported)) throw conflict();
        // 旧私图回执仍用 UUID 存储，按同一归档内唯一可签的类别绑定回原事项。
        var privateRefs = supported.stream().filter(MarketingOwnedMaterialInventory::validRef)
                .collect(java.util.stream.Collectors.toMap(ref -> "PRIVATE_IMAGE:" + ref.substring(ref.indexOf(':') + 1),
                        java.util.function.Function.identity()));
        var distinct = new HashSet<String>();
        var seen = new HashSet<String>();
        var accepted = new HashSet<String>();
        int valid = 0;
        int awaiting = supported.size();
        int invalid = 0;
        for (var row : rows) {
            String ref = row.ref().startsWith("PRIVATE_IMAGE:") ? privateRefs.get(row.ref()) : row.ref();
            if (ref == null || !supported.contains(ref) || !seen.add(ref)
                    || !expected.get(ref).version().equals(row.digest())
                    || row.assignmentVersion() != active.assignment().version() || row.dutyVersion() != active.duty().version()
                    || row.receiver() != active.subject().receiver() || row.issuer() < 1 || row.issuer() == row.receiver()
                    || row.issuedAt() == null || row.expiresAt() == null
                    || row.issuedAt().isBefore(frozen.checkedAt()) || row.issuedAt().isAfter(now)
                    || !row.issuedAt().isBefore(row.expiresAt()) || row.expiresAt().isAfter(inventory.evidenceExpiresAt())
                    || (row.receipt() == null) != (row.receivedAt() == null)
                    || (row.receipt() == null) != (row.requestKey() == null)) throw conflict();
            if (row.receipt() != null) {
                if (!canonicalUuid(row.receipt()) || !distinct.add(row.receipt())
                        || row.receivedAt().isBefore(row.issuedAt()) || row.receivedAt().isAfter(now)
                        || !row.receivedAt().isBefore(row.expiresAt())) throw conflict();
            }
            if (row.revokedAt() != null || !now.isBefore(row.expiresAt())) {
                awaiting--;
                invalid++;
            } else if (row.receipt() != null) {
                awaiting--;
                valid++;
                accepted.add(ref);
            }
        }
        return new AuditRows(new Result(valid, awaiting, invalid, expected.size() - supported.size(),
                MarketingHandoffIntegrity.Review.INCOMPLETE_INVENTORY),Set.copyOf(accepted));
    }

    private record AuditRows(Result result,Set<String> validRefs) { }

    private static TransactionTemplate readOnly(DataSourceTransactionManager manager, int isolation) {
        var tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(isolation);
        tx.setReadOnly(true);
        return tx;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private static boolean canonicalUuid(String value) {
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException malformed) { return false; }
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    record Result(int validReceipts, int awaitingReceipt, int invalidPermit, int uncoveredItems,
                  MarketingHandoffIntegrity.Review closureBlocker) { }

    private record CheckedTransfer(Selection selection, MarketingHandoffTransferCheck.Verified proof) { }

    private record Inspection(List<Row> rows, ReviewEvidence evidence) { }

    private record Row(String ref, long assignmentVersion, long dutyVersion, long receiver, String digest, long issuer,
                       Instant issuedAt, Instant expiresAt, Instant revokedAt, String requestKey, String receipt,
                       Instant receivedAt) { }
}
