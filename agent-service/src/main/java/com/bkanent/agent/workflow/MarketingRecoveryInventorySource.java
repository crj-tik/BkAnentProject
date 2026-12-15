package com.bkanent.agent.workflow;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.RequestProof;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ResponseProof;
import com.bkanent.common.a2a.workflow.MarketingSaveLineage;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** Agent 权威账源的只读内部签名适配。无注册入口、无本人会话替代、无重试执行。 */
final class MarketingRecoveryInventorySource {
    private final SupervisedDraftStore store;
    private final SupervisedPublicationStore publications;
    private final Clock clock;
    private final String marketingKeyId;
    private final PublicKey marketingKey;
    private final String sourceKeyId;
    private final PrivateKey sourceKey;
    private final TransactionTemplate reads;

    MarketingRecoveryInventorySource(JdbcTemplate db, ObjectMapper mapper, Clock clock, String marketingKeyId,
            PublicKey marketingKey, String sourceKeyId, PrivateKey sourceKey) {
        var transactions = new DataSourceTransactionManager(Objects.requireNonNull(db.getDataSource()));
        this.store = new SupervisedDraftStore(db, mapper, transactions);
        this.publications = new SupervisedPublicationStore(db, mapper, transactions);
        this.clock = clock;
        this.marketingKeyId = marketingKeyId;
        this.marketingKey = marketingKey;
        this.sourceKeyId = sourceKeyId;
        this.sourceKey = sourceKey;
        reads = new TransactionTemplate(transactions);
        reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        reads.setReadOnly(true);
    }

    // 独立签名域不接受旧盘点请求；返回的否定仅表示本域窄范围未观察到阻断。
    MarketingRecoveryInventoryProof.BlockerProof observeBlocker(RequestProof proof) {
        var scope = MarketingRecoveryInventoryProof.verifyBlockerRequest(proof, marketingKeyId, marketingKey, clock.instant()).scope();
        try {
            return Objects.requireNonNull(reads.execute(tx -> {
                var at = clock.instant();
                boolean blocked = store.hasUnverifiedHandoffWorkflow(Long.toString(scope.outgoing()),
                        scope.company(), scope.department(), at.toEpochMilli(), MarketingRecoveryInventoryProof.LIMIT);
                MarketingRecoveryInventoryProof.verifyBlockerRequest(proof, marketingKeyId, marketingKey, clock.instant());
                return MarketingRecoveryInventoryProof.blockerResponse(proof, blocked, at, sourceKeyId, sourceKey);
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    MarketingRecoveryInventoryProof.ReviewInventoryProof observeLiveReviewInventory(RequestProof proof) {
        var original=MarketingRecoveryInventoryProof.verifyReviewInventoryRequest(proof,marketingKeyId,marketingKey,clock.instant());
        var scope=original.scope();
        try {
            return Objects.requireNonNull(reads.execute(tx->{
                var at=clock.instant();
                var sample=store.liveReviewInventory(Long.toString(scope.outgoing()),scope.company(),scope.department(),
                        at.toEpochMilli(),Instant.ofEpochSecond(original.expiresAt()).toEpochMilli(),MarketingRecoveryInventoryProof.LIMIT);
                var rows=sample.items().stream().map(item->{
                    var review=item.approval();
                    return MarketingRecoveryInventoryProof.reviewItem(scope,review.runId(),item.request(),review.approvalId(),
                            review.contentId(),review.revision(),review.contentHash(),sourceKey);
                }).sorted(java.util.Comparator.comparing(MarketingRecoveryInventoryProof.ReviewItem::opaqueRef)).toList();
                MarketingRecoveryInventoryProof.verifyReviewInventoryRequest(proof,marketingKeyId,marketingKey,clock.instant());
                var coverage=!sample.complete()?MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN
                        :rows.isEmpty()?MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY:MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS;
                return MarketingRecoveryInventoryProof.reviewInventoryResponse(proof,coverage,rows,at,sourceKeyId,sourceKey);
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    MarketingRecoveryInventoryProof.InFlightProof observeOriginalInFlight(RequestProof proof) {
        var original=MarketingRecoveryInventoryProof.verifyInFlightRequest(proof,marketingKeyId,marketingKey,clock.instant());
        var scope=original.scope();
        try {
            return Objects.requireNonNull(reads.execute(tx->{
                var now=clock.instant();
                var sample=store.inspectOriginalInFlight(Long.toString(scope.outgoing()),scope.company(),scope.department(),
                        now.toEpochMilli(),MarketingRecoveryInventoryProof.LIMIT);
                var rows=sample.items().stream().map(item->MarketingRecoveryInventoryProof.inFlightItem(original,item.save(),
                        item.decision(),item.admissionHash(),sourceKey))
                        .sorted(java.util.Comparator.comparing(MarketingRecoveryInventoryProof.InFlightItem::opaqueRef)).toList();
                MarketingRecoveryInventoryProof.verifyInFlightRequest(proof,marketingKeyId,marketingKey,clock.instant());
                var coverage=!sample.complete()?MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN
                        :rows.isEmpty()?MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY:MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS;
                return MarketingRecoveryInventoryProof.inFlightResponse(proof,coverage,rows,now,sourceKeyId,sourceKey);
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    MarketingRecoveryInventoryProof.PrepareProof observeOriginalPrepare(RequestProof proof) {
        var original=MarketingRecoveryInventoryProof.verifyPrepareInventoryRequest(proof,marketingKeyId,marketingKey,clock.instant());
        var scope=original.scope();
        try {
            return Objects.requireNonNull(reads.execute(tx->{
                var now=clock.instant();
                var anchors=publications.originalPendingPrepare(Long.toString(scope.outgoing()),scope.company(),scope.department(),
                        Instant.ofEpochSecond(original.expiresAt()).toEpochMilli(),MarketingRecoveryInventoryProof.LIMIT);
                var rows=anchors==null?java.util.List.<MarketingRecoveryInventoryProof.PrepareItem>of():anchors.stream()
                        .map(a->MarketingRecoveryInventoryProof.prepareItem(original,a,sourceKey))
                        .sorted(java.util.Comparator.comparing(MarketingRecoveryInventoryProof.PrepareItem::opaqueRef)).toList();
                MarketingRecoveryInventoryProof.verifyPrepareInventoryRequest(proof,marketingKeyId,marketingKey,clock.instant());
                var coverage=anchors==null?MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN
                        :rows.isEmpty()?MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY:MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS;
                return MarketingRecoveryInventoryProof.prepareInventoryResponse(proof,coverage,rows,now,sourceKeyId,sourceKey);
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    MarketingRecoveryInventoryProof.PrepareReceiptProof observePrepareReceipt(
            MarketingRecoveryInventoryProof.PrepareReceiptRequest signed) {
        var proof=MarketingRecoveryInventoryProof.verifyPrepareReceiptRequest(signed,marketingKeyId,marketingKey,clock.instant());
        var request=proof.request();
        var scope=request.scope();
        try {
            return Objects.requireNonNull(reads.execute(tx->{
                var anchors=publications.originalPendingPrepare(Long.toString(scope.outgoing()),scope.company(),scope.department(),
                        Instant.ofEpochSecond(request.expiresAt()).toEpochMilli(),MarketingRecoveryInventoryProof.LIMIT);
                if (anchors==null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var exact=anchors.stream().map(anchor->MarketingRecoveryInventoryProof.prepareItem(request,anchor,sourceKey))
                        .filter(item->item.opaqueRef().equals(proof.opaqueRef()) && item.versionDigest().equals(proof.versionDigest())).toList();
                // 原等待、原稿版和零在途都必须仍然存在。旧只读清单或确证空不能签发单项。
                if (exact.size()!=1) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                var now=clock.instant();
                MarketingRecoveryInventoryProof.verifyPrepareReceiptRequest(signed,marketingKeyId,marketingKey,now);
                return MarketingRecoveryInventoryProof.prepareReceiptProof(signed,exact.get(0),now,sourceKeyId,sourceKey);
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    MarketingRecoveryInventoryProof.ClickProof observeOriginalClicks(RequestProof proof) {
        var original=MarketingRecoveryInventoryProof.verifyClickInventoryRequest(proof,marketingKeyId,marketingKey,clock.instant());
        var scope=original.scope();
        try {
            return Objects.requireNonNull(reads.execute(tx->{
                var now=clock.instant();
                var anchors=publications.originalPublicationClicks(Long.toString(scope.outgoing()),scope.company(),scope.department(),
                        Instant.ofEpochSecond(original.expiresAt()).toEpochMilli(),MarketingRecoveryInventoryProof.LIMIT);
                var rows=anchors==null?java.util.List.<MarketingRecoveryInventoryProof.ClickItem>of():anchors.stream()
                        .map(a->MarketingRecoveryInventoryProof.clickItem(original,a,sourceKey))
                        .sorted(java.util.Comparator.comparing(MarketingRecoveryInventoryProof.ClickItem::opaqueRef)).toList();
                MarketingRecoveryInventoryProof.verifyClickInventoryRequest(proof,marketingKeyId,marketingKey,clock.instant());
                var coverage=anchors==null?MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN
                        :rows.isEmpty()?MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY:MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS;
                return MarketingRecoveryInventoryProof.clickInventoryResponse(proof,coverage,rows,now,sourceKeyId,sourceKey);
            }));
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    ResponseProof observe(RequestProof proof) {
        var scope = MarketingRecoveryInventoryProof.verifyRequest(proof, marketingKeyId, marketingKey, clock.instant()).scope();
        var actor = Long.toString(scope.outgoing());
        try {
            var sample = Objects.requireNonNull(reads.execute(tx -> {
                var at = clock.instant();
                var pending = store.originalRecoveryCandidates(actor, scope.company(), scope.department(), at.toEpochMilli(),
                        MarketingRecoveryInventoryProof.LIMIT + 1);
                // 上限不是完整性证明；不能在溢出时把截断的结果当成一次已盘点。
                if (pending.size() > MarketingRecoveryInventoryProof.LIMIT) {
                    throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                }
                var evidence = new ArrayList<MarketingSaveLineage.AgentCommand>();
                var returns = new ArrayList<MarketingReturnLineage.Pending>();
                for (var row : pending) {
                    var save = store.readSaveLineage(actor, scope.company(), scope.department(), row.run(), row.request())
                            .filter(command -> command.accepted() == null);
                    if (save.isPresent()) evidence.add(save.get());
                    else store.readPendingReturn(actor, scope.company(), scope.department(), row.run(), row.request()).ifPresent(returns::add);
                }
                return MarketingRecoveryInventoryProof.response(proof, evidence, returns,
                        pending.size() - evidence.size() - returns.size(), at, sourceKeyId, sourceKey);
            }));
            MarketingRecoveryInventoryProof.verifyRequest(proof, marketingKeyId, marketingKey, clock.instant());
            return sample;
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }
}
