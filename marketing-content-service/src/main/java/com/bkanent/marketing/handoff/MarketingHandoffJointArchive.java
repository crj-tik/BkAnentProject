package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.ListingHandoffTransferReceipt.Subject;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.PublicationHandoffBeforeSend;
import com.bkanent.marketing.campaign.PublicationHandoffCaseLedger;
import com.bkanent.marketing.campaign.PublicationHandoffListingQueueLossLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger;
import com.bkanent.marketing.campaign.PublicationHandoffSingleQueueLossLedger;
import com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.SiteHandoffTarget;
import com.bkanent.marketing.campaign.PublicationVerificationQuery.GroupQueueLossView;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory;
import com.bkanent.marketing.draft.MarketingSaveLineageReader;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Entry;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.EvidencePair;
import com.bkanent.marketing.handoff.MarketingHandoffScope.Scope;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.bkanent.common.a2a.workflow.MarketingSaveLineage.MarketingSave;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 已接账源的内部历史证据。没有封账、签收、代办或权限授予入口。 */
final class MarketingHandoffJointArchive {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final String READ = """
            SELECT cut_version,evidence_json,item_json,item_hash,observed_at FROM marketing_handoff_joint_cut
            WHERE assignment_ref=? AND department_id=?
            """;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MarketingHandoffScope gate;
    private final MarketingHandoffOpenWorkCut current;
    private final ObjectMapper codec = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final TransactionTemplate reads;
    private final TransactionTemplate beforeSendReads;
    private final TransactionTemplate writes;

    MarketingHandoffJointArchive(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
        gate = new MarketingHandoffScope(new MarketingHandoffEvidenceLedger(jdbc, clock));
        current = new MarketingHandoffOpenWorkCut(jdbc, clock);
        var transactions = new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        reads = transaction(transactions, true);
        beforeSendReads = transaction(transactions, true);
        beforeSendReads.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        writes = transaction(transactions, false);
    }

    Snapshot capture(long outgoing) {
        return guarded(() -> {
            var scope = Objects.requireNonNull(reads.execute(tx -> gate.authorize(outgoing)));
            long department = MarketingHandoffScope.department();
            var assignment = scope.pair().assignment().key().ref();
            // 先记归档头再读业务切片，避免慢读用较旧业务事实覆盖较新归档。
            var prior = reads.execute(tx -> latest(assignment, department));
            var observation = current.observe(outgoing);
            var cut = observation.cut();
            if (!cut.pair().equals(scope.pair()) || cut.department() != department) throw conflict();
            var payload = project(cut.rows());
            String content = encode(payload, MAX_BYTES);
            String evidence = encode(scope.pair(), 4096);
            current.requireCurrent(cut);
            return Objects.requireNonNull(writes.execute(tx -> {
                recheck(scope, department);
                var head = latest(assignment, department);
                if (identical(head, scope.pair(), payload)) return checked(scope, department, head);
                if (!Objects.equals(prior, head)) throw conflict();
                long version = head == null ? 1 : Math.incrementExact(head.snapshot().ref().version());
                var ref = new Ref(assignment, department, version);
                var observedAt = observation.asOf();
                String digest = digest(ref, evidence, content, observedAt);
                try {
                    // 相同部门和指派共用一个版本槽。竞争只接受完全相同的结果，不覆盖赢家。
                    jdbc.update("""
                            INSERT INTO marketing_handoff_joint_cut
                                (assignment_ref,department_id,cut_version,evidence_json,item_json,item_hash,observed_at)
                            VALUES (?,?,?,?,?,?,?)
                            """, assignment.toString(), department, version, evidence, content, digest,
                            Timestamp.from(observedAt));
                } catch (DuplicateKeyException raced) {
                    var winner = latest(assignment, department);
                    if (!identical(winner, scope.pair(), payload)) throw conflict();
                    return checked(scope, department, winner);
                }
                recheck(scope, department);
                return new Snapshot(ref, observedAt, digest, payload);
            }));
        });
    }

    Snapshot read(long outgoing, Ref ref) {
        return guarded(() -> reads.execute(tx -> {
            var scope = gate.authorize(outgoing);
            var stored = load(scope, ref);
            return checked(scope, ref.department(), stored);
        }));
    }

    void requireCurrent(long outgoing, Ref ref) {
        matchCurrent(outgoing, ref);
    }

    ReviewEvidence reviewEvidence(long outgoing, Ref ref) {
        return evidence(outgoing, matchCurrent(outgoing, ref));
    }

    ReviewEvidence reviewEvidenceForReceiptAudit(long outgoing, Ref ref) {
        var scope = gate.authorize(outgoing);
        var stored = load(scope, ref);
        return evidence(outgoing, matchCurrent(scope, stored, ref, current.observeForReceiptAudit(scope, ref.department())));
    }

    Snapshot currentFinalizeCut(long outgoing, Ref ref, Scope scope) {
        if (!com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE.equals(scope.operation())) {
            throw failure(AuthzErrorCode.PERMISSION_DENIED);
        }
        return matchCurrent(scope, load(scope, ref), ref,
                current.observeForReceiptAudit(scope, ref.department())).stored().snapshot();
    }

    ReviewEvidence reviewEvidenceForFinalize(long outgoing, Ref ref, Scope scope) {
        if (!com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE.equals(scope.operation())) throw failure(AuthzErrorCode.PERMISSION_DENIED);
        var stored = load(scope, ref);
        return evidence(outgoing, matchCurrent(scope, stored, ref, current.observeForReceiptAudit(scope, ref.department())));
    }

    List<PublicationHandoffBeforeSend.Item> diagnoseBeforeSend(long outgoing, Ref ref) {
        return guarded(() -> {
            var first = beforeSendSample(outgoing, ref);
            var fresh = beforeSendSample(outgoing, ref);
            // 时钟越界、占用写入或绑定改变不能继续复用旧样本；整个过程只返回诊断。
            if (!first.equals(fresh)) throw conflict();
            return fresh;
        });
    }

    TransferCheck prepareTransferCheck(long outgoing, Ref ref, long expectedReceiver, String decisionId) {
        return guarded(() -> {
            var ingress = AuthzRequestScope.requireCurrent();
            var first = transferSample(outgoing, ref, expectedReceiver, decisionId);
            var fresh = transferSample(outgoing, ref, expectedReceiver, decisionId);
            // 重读排除归档、用权或占用的可见变更；核对号从服务侧生成，不允许调用者填写事实。
            if (!first.equals(fresh) || AuthzRequestScope.requireCurrent() != ingress) throw conflict();
            var signedUntil = Instant.ofEpochSecond(AuthzDeadlines.effectiveDeadline(
                    ingress.context(), ingress.snapshot(), ingress.freshness()));
            var now = clock.instant();
            var deadline = now.plusSeconds(5);
            if (fresh.until().isBefore(deadline)) deadline = fresh.until();
            if (signedUntil.isBefore(deadline)) deadline = signedUntil;
            if (deadline.getEpochSecond() <= now.getEpochSecond()) throw failure(AuthzErrorCode.EXPIRED);
            return new TransferCheck(subject(ref, fresh, UUID.randomUUID()), deadline);
        });
    }

    void recheckTransferCheck(TransferCheck original, Ref ref) {
        guarded(() -> {
            var expected = original.subject();
            var fresh = transferSample(expected.outgoing(), ref, expected.receiver(), expected.decisionId());
            // 验签成功后仍核现行范围；原签发结果不能替代在岗、用权或原稿状态。
            if (!expected.equals(subject(ref, fresh, expected.requestNonce())) || original.until().isAfter(fresh.until())) {
                throw conflict();
            }
            if (!clock.instant().isBefore(original.until())) throw failure(AuthzErrorCode.EXPIRED);
            return Boolean.TRUE;
        });
    }

    void recheckWaitingCaseForAudit(long outgoing, Ref ref, long receiver, String decision,
            MarketingHandoffTransferCheck.Verified transfer) {
        var sample = transferSample(outgoing, ref, receiver, decision);
        // 原终审事项必须是对应的单图或双图；只读复核不拿签收事务的写锁。
        if (PublicationHandoffCaseLedger.waitingReceiptSubject(sample.item()).filter(decision::equals).isEmpty()) {
            throw conflict();
        }
        transfer.require(subject(ref, sample, transfer.nonce()), clock.instant());
    }

    private static Subject subject(Ref ref, TransferSample sample, UUID nonce) {
        var pair = sample.pair();
        var target = sample.item().target();
        var decision = sample.item().decisions().get(0);
        var source = sample.item().transferSource();
        return new Subject(nonce, ref.assignment(), pair.assignment().version(),
                pair.duty().version(), ref.version(), sample.digest(), pair.subject().company(), ref.department(),
                pair.subject().outgoing(), pair.subject().receiver(), target.contentId(), decision.draftRevision(),
                decision.contentDigest(), decision.decisionId(), target.accountId(), decision.bindingVersion(),
                source.listingId(), source.listingVersion(), source.basis());
    }

    private TransferSample transferSample(long outgoing, Ref ref, long expectedReceiver, String decisionId) {
        return Objects.requireNonNull(beforeSendReads.execute(tx -> {
            var scope = gate.authorize(outgoing);
            var pair = scope.pair();
            if (pair.subject().receiver() != expectedReceiver) throw failure(AuthzErrorCode.PERMISSION_DENIED);
            var stored = load(scope, ref);
            var snapshot = stored.snapshot();
            var choices = snapshot.payload().caseWork().stream().filter(item -> item.decisions().stream()
                    .anyMatch(decision -> decision.decisionId().equals(decisionId))).toList();
            if (choices.size() != 1 || !PublicationHandoffBeforeSend.permitsTransferCheck(jdbc, outgoing,
                    ref.department(), clock.millis(), choices.get(0))) throw conflict();
            var matched = matchCurrent(scope, stored, ref, current.observeForReceiptAudit(scope, ref.department()));
            if (matched.checkedAt().isBefore(snapshot.observedAt()) || !matched.checkedAt().isBefore(matched.until())) {
                throw conflict();
            }
            return new TransferSample(pair, snapshot.digest(), choices.get(0), recheck(scope, ref.department()));
        }));
    }

    private List<PublicationHandoffBeforeSend.Item> beforeSendSample(long outgoing, Ref ref) {
        return Objects.requireNonNull(beforeSendReads.execute(tx -> {
            var scope = gate.authorize(outgoing);
            var stored = load(scope, ref);
            var matched = matchCurrent(scope, stored, ref, current.observeForReceiptAudit(scope, ref.department()));
            var payload = stored.snapshot().payload();
            return PublicationHandoffBeforeSend.diagnose(jdbc, codec, outgoing, ref.department(),
                    matched.checkedAt().toEpochMilli(), payload.listingWork(), payload.caseWork());
        }));
    }

    private ReviewEvidence evidence(long outgoing, Matched matched) {
        var snapshot = matched.stored().snapshot();
        if (matched.checkedAt().isBefore(snapshot.observedAt()) || !matched.checkedAt().isBefore(matched.until())) {
            throw conflict();
        }
        var items = MarketingHandoffReviewItems.from(snapshot.payload(), item -> digest(encode(item, MAX_BYTES)));
        var frozen = inventory(snapshot.ref(), outgoing, snapshot.observedAt(), matched.until(), items);
        var rechecked = inventory(snapshot.ref(), outgoing, matched.checkedAt(), matched.until(), items);
        var supported = new HashSet<String>();
        var materials = snapshot.payload().materials();
        var occurrences = materials.stream().collect(java.util.stream.Collectors.groupingBy(Entry::id,
                java.util.stream.Collectors.counting()));
        materials.stream().filter(item -> item.privateForReceipt() && occurrences.get(item.id()) == 1)
                .forEach(item -> supported.add(item.ref()));
        snapshot.payload().tradeDrafts().stream().filter(item -> item.pending() != null)
                .forEach(item -> supported.add("TRADE_DRAFT:" + item.draftId()));
        if (snapshot.payload().tradeDrafts().stream().anyMatch(MarketingHandoffJointArchive::scopedDraftState)
                && TradeMarketingDraftRecoveryService.scopedReceiptSourceInstalled(jdbc)) {
            var actor = matched.stored().pair().subject();
            var verified = new HashSet<>(TradeMarketingDraftRecoveryService.readScopedUnsubmittedOrReturned(jdbc,
                    actor.outgoing(), actor.company(), snapshot.ref().department(), 500));
            // 缺少原组织证据的是不可签事项，不用当前部门填补，也不重写原归档。
            snapshot.payload().tradeDrafts().stream().filter(verified::contains)
                    .forEach(item -> supported.add("TRADE_DRAFT:" + item.draftId()));
        }
        supported.addAll(receivableWorkflowRefs(snapshot, matched.stored().pair()));
        snapshot.payload().siteLoss().forEach(target -> target.affectedImages()
                .forEach(image -> supported.add("SITE_LOSS:" + image.loss())));
        snapshot.payload().listingWork().stream().filter(row ->
                        PublicationHandoffQueueLedger.matchesCurrentReceiptAttempt(jdbc, outgoing, snapshot.ref().department(), row))
                .forEach(row -> supported.add(MarketingHandoffReviewItems.listingReference(row)));
        snapshot.payload().listingWork().stream().filter(row ->
                        PublicationHandoffBeforeSend.matchesListingWaitingReceipt(jdbc, codec, outgoing,
                                snapshot.ref().department(), row, false))
                .forEach(row -> supported.add(MarketingHandoffReviewItems.listingReference(row)));
        snapshot.payload().caseWork().stream().filter(row ->
                        PublicationHandoffCaseLedger.matchesCurrentReceiptAttempt(jdbc, outgoing, snapshot.ref().department(), row))
                .forEach(row -> supported.add(MarketingHandoffReviewItems.caseReference(row)));
        MarketingHandoffQueueLossReceiptEvidence.project(snapshot.payload()).stream()
                .filter(MarketingHandoffQueueLossReceiptEvidence.Episode::signable).forEach(row -> supported.add(row.ref()));
        snapshot.payload().externalResolution().stream()
                .filter(row -> row.state()==MarketingHandoffExternalResolution.State.NEEDS_RESULT_VERIFICATION)
                .forEach(row -> supported.add(MarketingHandoffReviewItems.externalReference(row)));
        return new ReviewEvidence(matched.stored().pair(), frozen, rechecked, Set.copyOf(supported));
    }

    private Matched matchCurrent(long outgoing, Ref ref) {
        return guarded(() -> reads.execute(tx -> {
            var scope = gate.authorize(outgoing);
            var stored = load(scope, ref);
            return matchCurrent(scope, stored, ref, current.observe(outgoing));
        }));
    }

    private Matched matchCurrent(Scope scope, Stored stored, Ref ref, MarketingHandoffOpenWorkCut.Observation observation) {
        var cut = observation.cut();
        // 旧版能原样回读不等于还能使用；只准查看仍相符的部分证据，不证明已盘完。
        if (!cut.pair().equals(scope.pair()) || cut.department() != ref.department()
                || !stored.snapshot().payload().equals(project(cut.rows()))
                || !Objects.equals(stored, latest(ref.assignment(), ref.department()))) throw conflict();
        return new Matched(stored, observation.asOf(), recheck(scope, ref.department()));
    }

    private static MarketingHandoffIntegrity.Inventory inventory(Ref ref, long outgoing, Instant at, Instant until,
            List<MarketingHandoffIntegrity.Item> items) {
        // 部分清单的逐项引用可以核对；没有全量未结账源时，绝不返回可办结的完整证据。
        return new MarketingHandoffIntegrity.Inventory(ref.assignment() + ":" + ref.department(), ref.version(),
                outgoing, true, false, at, until, items);
    }

    // 仅内部签收事务可核对私有导入条目。绝不返回清单、完整性证明或原图。
    String verifyPrivateReceiptItem(Ref ref, EvidencePair pair, UUID image) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw unavailable();
        }
        var head = latest(ref.assignment(), ref.department());
        if (head == null || !head.snapshot().ref().equals(ref) || !head.pair().equals(pair)) throw conflict();
        var candidates = head.snapshot().payload().materials().stream()
                .filter(entry -> entry.id().equals(image)).toList();
        if (candidates.size() != 1 || !candidates.get(0).privateForReceipt()) throw conflict();
        var item = candidates.get(0);
        var current = MarketingOwnedMaterialInventory.lockPrivateReceiptCandidates(jdbc, pair.subject().outgoing(), item);
        // 归档摘要包含类别、作者账源上的图版、分享状态及原衍生谱系；同字节不能代替同一事项。
        if (!current.equals(candidates)) throw conflict();
        return digest(encode(item, MAX_BYTES));
    }

    void recheckWorkflowReceiptSupport(Ref ref, Scope scope, Set<String> support) {
        var stored = load(scope, ref);
        if (!stored.equals(latest(ref.assignment(), ref.department()))) throw conflict();
        var currentRefs = receivableWorkflowRefs(stored.snapshot(), scope.pair());
        var previousRefs = support.stream().filter(candidate -> candidate.startsWith("WORKFLOW_DRAFT:"))
                .collect(java.util.stream.Collectors.toSet());
        // 在审或通过状态可以在不改稿版时变化，不能只重读回执或比较归档摘要。
        if (!currentRefs.equals(previousRefs)) throw conflict();
    }

    private Set<String> receivableWorkflowRefs(Snapshot snapshot, EvidencePair pair) {
        return snapshot.payload().workflowSaves().stream()
                .filter(row -> receivableWorkflow(row, snapshot.ref(), pair, false))
                .map(row -> "WORKFLOW_DRAFT:" + row.outcome().content())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private boolean receivableWorkflow(MarketingSave row, Ref ref, EvidencePair pair, boolean lock) {
        var subject = pair.subject();
        return MarketingSaveLineageReader.stillReceivable(jdbc, codec, row, subject.outgoing(), subject.company(),
                ref.department(), lock);
    }

    private static boolean scopedDraftState(HandoffDraft draft) {
        return draft.pending() == null && ("UNSUBMITTED".equals(draft.state()) || "CHANGES_REQUESTED".equals(draft.state()));
    }

    String verifyWaitingCaseReceipt(Ref ref, EvidencePair pair, String decision, MarketingHandoffTransferCheck.Verified transfer) {
        var head = latest(ref.assignment(), ref.department());
        if (head == null || !head.snapshot().ref().equals(ref) || !head.pair().equals(pair)) throw conflict();
        var snapshot = head.snapshot();
        var frozen = snapshot.payload().caseWork().stream().filter(row ->
                PublicationHandoffCaseLedger.waitingReceiptSubject(row).filter(decision::equals).isPresent()).toList();
        if (frozen.size() != 1 || !PublicationHandoffCaseLedger.lockCurrentWaitingReceipt(jdbc,
                pair.subject().outgoing(), ref.department(), frozen.get(0))) throw conflict();
        if (transfer != null) {
            // 签收前只做本地重核与验签；证明与此刻原稿、当前归档及指定人必须逐字段相同。
            var sample = new TransferSample(pair, snapshot.digest(), frozen.get(0), clock.instant());
            transfer.require(subject(ref, sample, transfer.nonce()), clock.instant());
        }
        return digest(encode(frozen.get(0), MAX_BYTES));
    }

    Instant verifyPendingWorkflowReviewReceipt(Ref ref,EvidencePair pair,String opaque,String digest,Instant now) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw unavailable();
        }
        var head=latest(ref.assignment(),ref.department());
        if (head==null || !head.snapshot().ref().equals(ref) || !head.pair().equals(pair)) throw conflict();
        var checked=MarketingPendingReviewReceiptSource.read(jdbc,ref,pair,now).items().stream()
                .filter(item->opaque.equals(item.opaqueRef()) && digest.equals(item.version())).toList();
        if (checked.size()!=1) throw conflict();
        // 原到期、已退回、重提新挑战或稿版漂移都不能沿用历史签收。
        return checked.get(0).until();
    }

    String verifyPendingReceiptItem(Ref ref, EvidencePair pair, MarketingHandoffItemReceipt.Kind kind, String subject,
            Instant now) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw unavailable();
        }
        var head = latest(ref.assignment(), ref.department());
        if (head == null || !head.snapshot().ref().equals(ref) || !head.pair().equals(pair)) throw conflict();
        var payload = head.snapshot().payload();
        if (kind == MarketingHandoffItemReceipt.Kind.TRADE_DRAFT) {
            var frozen = payload.tradeDrafts().stream().filter(row -> row.draftId().equals(subject)).toList();
            if (frozen.size() != 1) throw conflict();
            var item = frozen.get(0);
            var actor = pair.subject();
            // 待审沿用原回执。未送审和退回必须另外复核原组织和当前稿版，旧清单不能借权。
            boolean scopedDraft = scopedDraftState(item);
            if (scopedDraft && !TradeMarketingDraftRecoveryService.scopedReceiptSourceInstalled(jdbc)) throw conflict();
            var current = (scopedDraft
                    ? TradeMarketingDraftRecoveryService.readScopedDraftForReceipt(jdbc, actor.outgoing(),
                            actor.company(), ref.department(), subject)
                    : TradeMarketingDraftRecoveryService.readPendingReceiptDraft(jdbc, actor.outgoing(), subject))
                    .orElseThrow(MarketingHandoffJointArchive::conflict);
            if (!item.equals(current)) throw conflict();
            return digest(encode(current, MAX_BYTES));
        }
        if (kind == MarketingHandoffItemReceipt.Kind.WORKFLOW_DRAFT) {
            var candidates = payload.workflowSaves().stream()
                    .filter(row -> row.outcome().content().equals(subject)).toList();
            // 缺原出处的稿不能补凭据；收讫仅证明指定人接收本版，不继承原审结论或 Agent 的办理权。
            if (candidates.size() != 1 || !receivableWorkflow(candidates.get(0), ref, pair, true)) throw conflict();
            return digest(encode(candidates.get(0), MAX_BYTES));
        }
        if (kind == MarketingHandoffItemReceipt.Kind.LISTING_WAIT) {
            var matches = payload.listingWork().stream().filter(row ->
                    PublicationHandoffBeforeSend.listingWaitingSubject(row).filter(subject::equals).isPresent()).toList();
            if (matches.size() != 1 || !PublicationHandoffBeforeSend.matchesListingWaitingReceipt(jdbc, codec,
                    pair.subject().outgoing(), ref.department(), matches.get(0), true)) throw conflict();
            return digest(encode(matches.get(0), MAX_BYTES));
        }
        if (kind == MarketingHandoffItemReceipt.Kind.LISTING_MQ) {
            var frozen = payload.listingWork().stream().filter(PublicationHandoffQueueLedger::canAcknowledgeAttempt)
                    .filter(row -> subject.equals(row.attempt().messageKey())).toList();
            if (frozen.size() != 1) throw conflict();
            var attempt = PublicationHandoffQueueLedger.lockReceiptAttempt(jdbc, pair.subject().outgoing(),
                    ref.department(), frozen.get(0)).orElseThrow(MarketingHandoffJointArchive::conflict);
            return digest(encode(attempt, MAX_BYTES));
        }
        if (kind == MarketingHandoffItemReceipt.Kind.CASE_MQ) {
            var frozen = payload.caseWork().stream().filter(row -> row.attempt() != null
                    && subject.equals(row.attempt().messageKey())).toList();
            if (frozen.size() != 1) throw conflict();
            var attempt = PublicationHandoffCaseLedger.lockReceiptAttempt(jdbc, pair.subject().outgoing(),
                    ref.department(), frozen.get(0)).orElseThrow(MarketingHandoffJointArchive::conflict);
            return digest(encode(attempt, MAX_BYTES));
        }
        if (kind == MarketingHandoffItemReceipt.Kind.QUEUE_LOSS) {
            var frozen = MarketingHandoffQueueLossReceiptEvidence.project(payload).stream()
                    .filter(row -> row.subject().equals(subject) && row.signable()).toList();
            if (frozen.size() != 1) throw conflict();
            var exact = MarketingHandoffQueueLossReceiptEvidence.verify(jdbc, pair.subject().outgoing(),
                    ref.department(), frozen.get(0));
            return digest(encode(exact, MAX_BYTES));
        }
        if (kind==MarketingHandoffItemReceipt.Kind.EXTERNAL_RESULT) {
            return digest(encode(verifyExternalResult(ref,pair,subject,now),MAX_BYTES));
        }
        if (kind != MarketingHandoffItemReceipt.Kind.SITE_LOSS) throw conflict();
        var frozen = siteReferences(payload.siteLoss(), subject);
        var current = siteReferences(new com.bkanent.marketing.campaign.PublicationRightsDispositionLedger(jdbc)
                .readSiteReceiptLoss(pair.subject().outgoing(), ref.department(), subject, now).stream()
                .map(MarketingHandoffJointArchive::site).toList(), subject);
        if (frozen.size() != 1 || current.size() != 1 || !frozen.get(0).sameEpisode(current.get(0))) throw conflict();
        return digest(encode(frozen.get(0), MAX_BYTES));
    }

    MarketingHandoffExternalResolution.Item verifyExternalResult(Ref ref,EvidencePair pair,String subject,Instant now) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
        var head=latest(ref.assignment(),ref.department());
        if (head==null || !head.snapshot().ref().equals(ref) || !head.pair().equals(pair)) throw conflict();
        var items=head.snapshot().payload().externalResolution().stream()
                .filter(row -> row.attemptId().equals(subject)
                        && row.state()==MarketingHandoffExternalResolution.State.NEEDS_RESULT_VERIFICATION).toList();
        // 与真的结果核实共用原尝试锁，不能签收已核实、已纠正或者换代的结果。
        var locked=jdbc.queryForList("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt
                WHERE attempt_id=? AND actor_user_id=? AND department_id=? FOR UPDATE
                """,String.class,subject,pair.subject().outgoing(),ref.department());
        if (items.size()!=1 || locked.size()!=1 || !MarketingHandoffExternalResolution.read(jdbc,pair.subject().outgoing(),
                ref.department(),now).contains(items.get(0))) throw conflict();
        var who=pair.subject();
        // 受管旧尝试本身不等于原组织和原响应正本。写入与来源板使用同一 ATTEMPT_CLAIM 证明；
        // 仅阻止新的签发或收讫，不改历史回执，不把队列 UNKNOWN 当站外待核。
        var authoritative=MarketingExternalScopeSource.read(jdbc,codec,who.company(),ref.department(),
                who.outgoing(),who.receiver(),now,items).items();
        if (authoritative.size()!=1 || !items.get(0).equals(authoritative.get(0).item())) throw conflict();
        return items.get(0);
    }

    private static List<MarketingHandoffReviewItems.SiteReference> siteReferences(List<SiteTarget> targets, String loss) {
        return targets.stream().flatMap(target -> target.affectedImages().stream()
                .filter(image -> image.loss().equals(loss))
                .map(image -> new MarketingHandoffReviewItems.SiteReference(target.attempt(), target.receipt(),
                        target.account(), image))).toList();
    }

    private Stored load(Scope scope, Ref ref) {
        if (ref == null || ref.assignment() == null || ref.version() < 1 || ref.department() < 1) {
            throw failure(AuthzErrorCode.INVALID_ARGUMENT);
        }
        if (!scope.pair().assignment().key().ref().equals(ref.assignment())
                || ref.department() != MarketingHandoffScope.department()) throw failure(AuthzErrorCode.PERMISSION_DENIED);
        var stored = jdbc.query(READ + " AND cut_version=?",
                (rs, n) -> row(rs, ref.assignment(), ref.department()), ref.assignment().toString(),
                ref.department(), ref.version()).stream().findFirst().orElseThrow(MarketingHandoffJointArchive::conflict);
        if (!stored.pair().equals(scope.pair())) throw conflict();
        return stored;
    }

    private Stored latest(UUID assignment, long department) {
        return jdbc.query(READ + " ORDER BY cut_version DESC LIMIT 1",
                (rs, n) -> row(rs, assignment, department), assignment.toString(), department)
                .stream().findFirst().orElse(null);
    }

    private Stored row(ResultSet rs, UUID assignment, long department) throws SQLException {
        try {
            var ref = new Ref(assignment, department, rs.getLong("cut_version"));
            var at = rs.getTimestamp("observed_at").toInstant();
            String content = rs.getString("item_json");
            String evidence = rs.getString("evidence_json");
            String digest = rs.getString("item_hash");
            if (!bounded(content, MAX_BYTES) || !bounded(evidence, 4096)
                    || !digest(ref, evidence, content, at).equals(digest)) throw unavailable();
            var pair = codec.readValue(evidence, EvidencePair.class);
            var payload = codec.readValue(content, Payload.class);
            if (!assignment.equals(pair.assignment().key().ref())) throw unavailable();
            return new Stored(pair, new Snapshot(ref, at, digest, payload));
        } catch (JsonProcessingException | RuntimeException malformed) {
            throw unavailable();
        }
    }

    private Snapshot checked(Scope scope, long department, Stored stored) {
        recheck(scope, department);
        return stored.snapshot();
    }

    private Instant recheck(Scope scope, long department) {
        if (MarketingHandoffScope.department() != department) throw conflict();
        return gate.recheck(scope);
    }

    private static boolean identical(Stored candidate, EvidencePair pair, Payload payload) {
        return candidate != null && candidate.pair().equals(pair) && candidate.snapshot().payload().equals(payload);
    }

    private String encode(Object object, int limit) {
        try {
            String json = codec.writeValueAsString(object);
            if (!bounded(json, limit)) throw conflict();
            return json;
        } catch (JsonProcessingException malformed) {
            throw unavailable();
        }
    }

    private static boolean bounded(String text, int limit) {
        return text != null && text.length() <= limit && text.getBytes(StandardCharsets.UTF_8).length <= limit;
    }

    private static String digest(String value) {
        return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(Ref ref, String evidence, String content, Instant at) {
        var raw = "joint-cut-v1\n" + ref.assignment() + "\n" + ref.department() + "\n" + ref.version()
                + "\n" + at + "\n" + evidence + "\n" + content;
        return digest(raw);
    }

    private static TransactionTemplate transaction(DataSourceTransactionManager manager, boolean readOnly) {
        var tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setReadOnly(readOnly);
        return tx;
    }

    private static <T> T guarded(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException | TransactionException unavailable) {
            throw unavailable();
        }
    }

    private static Payload project(MarketingHandoffOpenWorkCut.Rows rows) {
        return new Payload("PARTIAL_V1", rows.materials(), rows.drafts(), rows.listings(), rows.cases(),
                rows.siteLosses().stream().map(MarketingHandoffJointArchive::site).toList(),
                rows.groupQueueLosses(), rows.singleQueueLosses(), rows.listingQueueLosses(), rows.workflowSaves(),rows.externalResolution());
    }

    private static SiteTarget site(SiteHandoffTarget target) {
        // 只保存站内确切引用、版本和截止，不复制外部目标标识或人工处置材料。
        return new SiteTarget(target.attemptId(), target.receiptId(), target.accountId(),
                target.affectedImages().stream().map(image -> {
                    var loss = image.loss();
                    var use = loss.use();
                    return new SiteImage(loss.lossId(), use.bindingVersion(), use.planId(), use.planVersion(),
                            use.snapshotHash(), use.contentId(), use.contentRevision(), use.contentHash(),
                            use.imageUuid(), use.imageVersion(), use.imageHash(), use.originalRightId(), loss.lossRightId(),
                            loss.lossInstant(), loss.deadline(), loss.status().name(), image.due());
                }).toList());
    }

    private static AuthzException failure(AuthzErrorCode code) { return new AuthzException(code); }
    private static AuthzException conflict() { return failure(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException unavailable() { return failure(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    record Ref(UUID assignment, long department, long version) { }
    record Snapshot(Ref ref, Instant observedAt, String digest, Payload payload) { }
    private record Stored(EvidencePair pair, Snapshot snapshot) { }
    private record Matched(Stored stored, Instant checkedAt, Instant until) { }
    private record TransferSample(EvidencePair pair, String digest, PublicationHandoffCaseLedger.Item item,
                                  Instant until) { }
    // 仅待发送核对的内部参数；未赋予签发、签收、代办或读取原资料的权限。
    record TransferCheck(Subject subject, Instant until) { }
    record ReviewEvidence(EvidencePair pair, MarketingHandoffIntegrity.Inventory frozen,
                          MarketingHandoffIntegrity.Inventory rechecked, Set<String> supportedReceiptRefs) { }

    // 版本内只有已列出的类型。未接的恢复、其他旧外渠和全域失权账源不是空数组，也不标为完整。
    record Payload(String coverage, List<Entry> materials, List<HandoffDraft> tradeDrafts,
                   List<PublicationHandoffQueueLedger.Item> listingWork, List<PublicationHandoffCaseLedger.Item> caseWork,
                   List<SiteTarget> siteLoss, List<GroupQueueLossView> groupQueueLoss,
                   List<PublicationHandoffSingleQueueLossLedger.Item> singleQueueLoss,
                   List<PublicationHandoffListingQueueLossLedger.Item> listingQueueLoss,
                   @JsonInclude(JsonInclude.Include.NON_EMPTY) List<MarketingSave> workflowSaves,
                   @JsonInclude(JsonInclude.Include.NON_EMPTY) List<MarketingHandoffExternalResolution.Item> externalResolution) {
        Payload {
            if (!"PARTIAL_V1".equals(coverage)) throw unavailable();
            materials = List.copyOf(materials);
            tradeDrafts = List.copyOf(tradeDrafts);
            listingWork = List.copyOf(listingWork);
            caseWork = List.copyOf(caseWork);
            siteLoss = List.copyOf(siteLoss);
            groupQueueLoss = List.copyOf(groupQueueLoss);
            singleQueueLoss = List.copyOf(singleQueueLoss);
            listingQueueLoss = List.copyOf(listingQueueLoss);
            // 旧归档缺该字段不改原序列化；新账源出现则同版比对要求重新采集。
            workflowSaves = workflowSaves == null ? List.of() : List.copyOf(workflowSaves);
            externalResolution = externalResolution == null ? List.of() : List.copyOf(externalResolution);
        }
    }

    record SiteTarget(String attempt, String receipt, long account, List<SiteImage> affectedImages) {
        SiteTarget { affectedImages = List.copyOf(affectedImages); }
    }
    record SiteImage(String loss, long bindingVersion, String plan, long planVersion, String planDigest,
                     String content, long contentRevision, String contentDigest, String image, long imageVersion,
                     String imageDigest, String originalRight, String endedRight, Instant lostAt, Instant deadline,
                     String dispositionStatus, boolean due) {
        SiteImage withDue(boolean next) {
            return new SiteImage(loss, bindingVersion, plan, planVersion, planDigest, content, contentRevision,
                    contentDigest, image, imageVersion, imageDigest, originalRight, endedRight, lostAt, deadline,
                    dispositionStatus, next);
        }
    }
}
