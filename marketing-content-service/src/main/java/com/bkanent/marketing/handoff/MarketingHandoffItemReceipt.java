package com.bkanent.marketing.handoff;

import static com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.Ref;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 逐项仅签收的内部事务，不注册入口，不提供素材权限、处置、移权或办结。 */
final class MarketingHandoffItemReceipt {
    static final String PATH = "/internal/marketing/handoff/private-receipt";
    static final String WORK_PATH = "/internal/marketing/handoff/work-receipt";
    static final String PENDING_REVIEW_PATH = "/internal/marketing/handoff/pending-review-receipt";
    private static final String AUDIENCE = "marketing-content-service";
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MarketingHandoffEvidenceLedger evidence;
    private final MarketingHandoffJointArchive archive;
    private final TransactionTemplate writer;
    private final com.bkanent.marketing.campaign.DepartmentPublicationReviewService review;

    MarketingHandoffItemReceipt(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.clock = Objects.requireNonNull(clock);
        this.evidence = new MarketingHandoffEvidenceLedger(jdbc, clock);
        this.archive = new MarketingHandoffJointArchive(jdbc, clock);
        this.review=new com.bkanent.marketing.campaign.DepartmentPublicationReviewService(jdbc,
                new com.bkanent.marketing.campaign.DepartmentPublicationAuthority(jdbc,new com.fasterxml.jackson.databind.ObjectMapper()),
                new com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger(jdbc));
        writer = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        writer.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    }

    void authorize(Intent intent, RequestBinding binding, String credentialDigest) {
        var actor = require(intent, Action.AUTHORIZE, binding, credentialDigest);
        if (actor == intent.target().receiver()) throw denied();
        inTransaction(() -> {
            var old = locked(intent.permit(), intent.target().kind());
            var authorityUntil = verifyTarget(intent.target(), false, null);
            var now = now();
            var expiry = Instant.ofEpochSecond(intent.expiry());
            // 授权依据必须是当前指派和在岗；回执不能反向延长任何许可期限。
            if (!now.isBefore(expiry) || expiry.isAfter(authorityUntil)) throw conflict();
            if (old != null) {
                if (old.revoked() || !old.target().equals(intent.target()) || old.issuer() != actor
                        || !old.expires().equals(expiry)) throw conflict();
            } else {
                insertPermit(intent, actor, now, expiry);
            }
            require(intent, Action.AUTHORIZE, binding, credentialDigest);
            verifyTarget(intent.target(), false, null);
            if (!now().isBefore(expiry)) throw conflict();
            return Boolean.TRUE;
        });
    }

    private void insertPermit(Intent intent, long issuer, Instant issuedAt, Instant expiry) {
        var target = intent.target();
        var kind = target.kind();
        var common = new Object[] {intent.permit().toString(), target.cut().assignment().toString(),
                target.cut().department(), target.cut().version(), target.assignmentVersion(), target.dutyVersion(),
                target.receiver(), target.subject(), target.itemDigest(), issuer, Timestamp.from(issuedAt), Timestamp.from(expiry)};
        // 私图保留既有表和命令格式；受管工作收讫是独立类型，不能通过更换类型借用许可。
        if (kind == Kind.PRIVATE_IMAGE) {
            jdbc.update("""
                    INSERT INTO marketing_handoff_private_receipt(
                      permit_ref,assignment_ref,department_id,cut_version,assignment_version,duty_version,
                      receiver_id,image_ref,item_digest,issued_by,issued_at,expires_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, common);
        } else {
            var typed = java.util.Arrays.copyOf(common, common.length + 1);
            typed[common.length] = kind.name();
            jdbc.update("""
                    INSERT INTO marketing_handoff_work_receipt(
                      permit_ref,assignment_ref,department_id,cut_version,assignment_version,duty_version,
                      receiver_id,work_ref,item_digest,issued_by,issued_at,expires_at,item_kind)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, typed);
        }
    }

    Receipt accept(Intent intent, RequestBinding binding, String credentialDigest) {
        return accept(intent, binding, credentialDigest, null);
    }

    Receipt accept(Intent intent, RequestBinding binding, String credentialDigest, MarketingHandoffTransferCheck.Verified transfer) {
        var actor = require(intent, Action.ACCEPT, binding, credentialDigest);
        if (actor != intent.target().receiver()
                || (intent.target().kind() == Kind.CASE_WAIT) != (transfer != null)) throw denied();
        return inTransaction(() -> {
            var permit = requirePermit(intent);
            if (permit.revoked() || !now().isBefore(permit.expires())) throw denied();
            verifyTarget(permit.target(), true, transfer);
            // 同一许可只认原请求键；撤权、改版和替换接手人后，历史回执不再用于签收。
            Receipt receipt = permit.receipt();
            if (receipt == null) {
                receipt = new Receipt(UUID.randomUUID(), intent.permit(), permit.target(), now());
                if (!receipt.receivedAt().isBefore(permit.expires())) throw denied();
                if (jdbc.update("""
                        UPDATE %s SET request_key=?,receipt_ref=?,received_at=?
                        WHERE permit_ref=? AND receipt_ref IS NULL AND revoked_at IS NULL
                        """.formatted(permit.target().kind().table()), intent.requestKey(), receipt.ref().toString(), Timestamp.from(receipt.receivedAt()),
                        intent.permit().toString()) != 1) throw conflict();
            } else if (!intent.requestKey().equals(permit.requestKey())) {
                throw conflict();
            }
            require(intent, Action.ACCEPT, binding, credentialDigest);
            verifyTarget(permit.target(), true, transfer);
            if (!now().isBefore(permit.expires())) throw denied();
            return receipt;
        });
    }

    void revoke(Intent intent, RequestBinding binding, String credentialDigest) {
        var actor = require(intent, Action.REVOKE, binding, credentialDigest);
        if (actor == intent.target().receiver()) throw denied();
        inTransaction(() -> {
            var permit = requirePermit(intent);
            // 原登记人可停止授权，不依赖现行指派仍可用；历史签收原样留存。
            if (actor != permit.issuer()) throw denied();
            if (!permit.revoked()) {
                jdbc.update("""
                        UPDATE %s SET revoked_by=?,revoked_at=?
                        WHERE permit_ref=? AND revoked_at IS NULL
                        """.formatted(permit.target().kind().table()), actor, Timestamp.from(now()), intent.permit().toString());
            }
            require(intent, Action.REVOKE, binding, credentialDigest);
            return Boolean.TRUE;
        });
    }

    private Permit requirePermit(Intent intent) {
        var permit = locked(intent.permit(), intent.target().kind());
        if (permit == null || !permit.target().equals(intent.target())) throw denied();
        return permit;
    }

    private Instant verifyTarget(Target target, boolean recipient, MarketingHandoffTransferCheck.Verified transfer) {
        long company = company();
        var cut = target.cut();
        var aKey = new MarketingHandoffEvidenceLedger.Key(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT, cut.assignment());
        var assignment = evidence.latest(aKey).orElseThrow(MarketingHandoffItemReceipt::denied);
        var pair = evidence.findCanonicalPair(company, assignment.subject().outgoing())
                .orElseThrow(MarketingHandoffItemReceipt::denied);
        if (!pair.assignment().key().equals(aKey) || pair.assignment().version() != target.assignmentVersion()
                || pair.duty().version() != target.dutyVersion() || pair.subject().receiver() != target.receiver()
                || pair.subject().company() != company) throw denied();
        if (recipient && AuthzRequestScope.requireBrokerIdentity() != pair.subject().broker()) throw denied();
        Instant itemUntil=null;
        if (target.kind()==Kind.EXTERNAL_RESULT && !recipient
                && !new MarketingHandoffScope(evidence).authorizeFinalize(pair.subject().outgoing()).pair().equals(pair)) throw conflict();
        if (target.kind()==Kind.PENDING_REVIEW) {
            if (!recipient) {
                // 独立审核者才可签发；收讫本人不继承终审权限。
                var scope=new MarketingHandoffScope(evidence).authorizeFinalize(pair.subject().outgoing());
                if (!scope.pair().equals(pair)) throw conflict();
            }
            itemUntil=archive.verifyPendingWorkflowReviewReceipt(cut,pair,target.subject(),target.itemDigest(),now());
        }
        // 使用真实最新指派、在岗、归档和作者图版，不信任外来可签集合或管理员角色标志。
        var actualDigest = target.kind() == Kind.PRIVATE_IMAGE
                ? archive.verifyPrivateReceiptItem(cut, pair, UUID.fromString(target.subject()))
                : target.kind() == Kind.CASE_WAIT ? archive.verifyWaitingCaseReceipt(cut, pair, target.subject(), transfer)
                : target.kind() == Kind.PENDING_REVIEW ? target.itemDigest()
                : archive.verifyPendingReceiptItem(cut, pair, target.kind(), target.subject(), now());
        if (!target.itemDigest().equals(actualDigest)) throw conflict();
        if (recipient && target.kind()==Kind.EXTERNAL_RESULT) {
            var pending=archive.verifyExternalResult(cut,pair,target.subject(),now());
            try { review.requireHandoffVerification(pending.attemptId(),pending.attemptVersion()); }
            catch (com.bkanent.marketing.campaign.CampaignDomainException notAuthorized) { throw denied(); }
        }
        var duty = evidence.latest(pair.duty().key()).orElseThrow(MarketingHandoffItemReceipt::denied);
        if (duty.version() != pair.duty().version() || !evidence.matchesCurrentPair(pair.assignment(), pair.duty(),
                pair.subject())) throw conflict();
        var activeUntil=assignment.until().isBefore(duty.until()) ? assignment.until() : duty.until();
        return itemUntil!=null && itemUntil.isBefore(activeUntil) ? itemUntil : activeUntil;
    }

    private long require(Intent intent, Action action, RequestBinding b, String credentialDigest) {
        if (intent == null || intent.action() != action) throw denied();
        boolean privateImage = intent.target().kind() == Kind.PRIVATE_IMAGE;
        AuthzRequestScope.requireOperation(action == Action.ACCEPT
                ? (privateImage ? ACCEPT_PRIVATE_RECEIPT : ACCEPT_WORK_RECEIPT)
                : (privateImage ? AUTHORIZE_PRIVATE_RECEIPT : AUTHORIZE_WORK_RECEIPT));
        boolean pending=intent.target().kind()==Kind.PENDING_REVIEW;
        if (pending && action!=Action.ACCEPT) {
            AuthzRequestScope.requireOperation(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE);
        }
        String path = privateImage ? PATH : pending ? PENDING_REVIEW_PATH : WORK_PATH;
        var c = AuthzRequestScope.requireCurrent().context();
        // 同一已验签身份不能把别的请求换成签收；变更项、版本、动作或键都会改变原始摘要。
        if (b == null || !"gateway".equals(b.callerService()) || !AUDIENCE.equals(b.audience())
                || !AUDIENCE.equals(c.audience()) || !"POST".equals(b.method()) || !path.equals(b.originalPath())
                || !path.equals(b.targetPath()) || !b.query().isEmpty() || b.runId() != null || b.sessionId() != null
                || c.runId() != null || c.sessionId() != null || !b.requestId().equals(c.requestId())
                || !b.nonce().equals(c.nonce()) || !b.policyDigest().equals(c.policyDigest())
                || !b.bodyHash().equals(AuthzCanonicalHash.bodyHash(intent.body()))
                || credentialDigest == null || !credentialDigest.matches("[a-f0-9]{64}")
                || !c.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, b))
                || now().getEpochSecond() >= b.expiresAtEpochSecond()
                || MarketingHandoffScope.department() != intent.target().cut().department()
                || company() != intent.target().cut().assignment().getMostSignificantBits()) throw denied();
        return AuthzRequestScope.actorId();
    }

    private long company() {
        var company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company == null || company < 1) throw denied();
        return company;
    }

    private Permit locked(UUID permit, Kind kind) {
        return jdbc.query("""
                SELECT * FROM %s WHERE permit_ref=? FOR UPDATE
                """.formatted(kind.table()), (rs, row) -> decode(permit, kind, rs), permit.toString())
                .stream().findFirst().orElse(null);
    }

    private static Permit decode(UUID permit, Kind kind, ResultSet rs) throws SQLException {
        var cut = new Ref(UUID.fromString(rs.getString("assignment_ref")), rs.getLong("department_id"),
                rs.getLong("cut_version"));
        if (kind != Kind.PRIVATE_IMAGE && !kind.name().equals(rs.getString("item_kind"))) throw denied();
        var target = new Target(cut, rs.getLong("assignment_version"), rs.getLong("duty_version"),
                rs.getLong("receiver_id"), kind, rs.getString(kind == Kind.PRIVATE_IMAGE ? "image_ref" : "work_ref"),
                rs.getString("item_digest"));
        var receiptRef = rs.getString("receipt_ref");
        var receipt = receiptRef == null ? null :
                new Receipt(UUID.fromString(receiptRef), permit, target, rs.getTimestamp("received_at").toInstant());
        return new Permit(target, rs.getLong("issued_by"), rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("revoked_at") != null, rs.getString("request_key"), receipt);
    }

    private <T> T inTransaction(Supplier<T> action) {
        for (int attempt = 0; ; attempt++) {
            try {
                return Objects.requireNonNull(writer.execute(tx -> action.get()));
            } catch (DuplicateKeyException duplicate) {
                throw conflict();
            } catch (ConcurrencyFailureException rolledBack) {
                // 并发争用回滚后仅按原命令再试一次；重新读锁定行，不能覆写赢家或绕过权限。
                if (attempt == 0) continue;
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            } catch (DataAccessException | TransactionException unavailable) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
        }
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    enum Action { AUTHORIZE, ACCEPT, REVOKE }

    enum Kind {
        PRIVATE_IMAGE, TRADE_DRAFT, WORKFLOW_DRAFT, SITE_LOSS, LISTING_MQ, CASE_MQ, QUEUE_LOSS, LISTING_WAIT, CASE_WAIT, EXTERNAL_RESULT, PENDING_REVIEW;

        private String table() {
            return this == PRIVATE_IMAGE ? "marketing_handoff_private_receipt" : "marketing_handoff_work_receipt";
        }
    }

    record Target(Ref cut, long assignmentVersion, long dutyVersion, long receiver, Kind kind, String subject,
                  String itemDigest) {
        private static final String UUID_RE = "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";

        Target(Ref cut, long assignmentVersion, long dutyVersion, long receiver, UUID image, String itemDigest) {
            this(cut, assignmentVersion, dutyVersion, receiver, Kind.PRIVATE_IMAGE,
                    image == null ? null : image.toString(), itemDigest);
        }
        Target {
            if (cut == null || cut.assignment() == null || cut.department() < 1 || cut.version() < 1
                    || assignmentVersion < 1 || dutyVersion < 1 || receiver < 1 || kind == null || subject == null
                    || !subject.matches((kind == Kind.TRADE_DRAFT ? "mtd-" : kind == Kind.WORKFLOW_DRAFT ? "mwd-" : kind == Kind.CASE_WAIT ? "(?:mgd-)?" : "") + UUID_RE
                        + (kind == Kind.QUEUE_LOSS ? ":[1-9]" : ""))
                    || itemDigest == null || !itemDigest.matches("[a-f0-9]{64}")) {
                throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            }
        }
    }

    record Intent(Action action, UUID permit, Target target, long expiry, String requestKey) {
        Intent {
            if (action == null || permit == null || target == null
                    || (action == Action.AUTHORIZE ? expiry < 1 || expiry > 4_102_444_800L : expiry != 0)
                    || (action == Action.ACCEPT ? requestKey == null || !requestKey.matches("[A-Za-z0-9._:-]{1,96}")
                            : requestKey != null)) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }

        byte[] body() {
            var cut = target.cut();
            boolean privateImage = target.kind() == Kind.PRIVATE_IMAGE;
            String domain = privateImage ? "private-handoff-receipt-v1" : "work-handoff-receipt-v1:" + target.kind().name();
            return String.join("\n", domain, action.name(), permit.toString(),
                    cut.assignment().toString(), Long.toString(cut.department()), Long.toString(cut.version()),
                    Long.toString(target.assignmentVersion()), Long.toString(target.dutyVersion()),
                    Long.toString(target.receiver()), target.subject(), target.itemDigest(),
                    Long.toString(expiry), requestKey == null ? "" : requestKey).getBytes(StandardCharsets.US_ASCII);
        }

        @Override public String toString() { return "营销事项签收命令[受限]"; }
    }

    record Receipt(UUID ref, UUID permit, Target target, Instant receivedAt) { }
    private record Permit(Target target, long issuer, Instant expires, boolean revoked, String requestKey, Receipt receipt) { }
}
