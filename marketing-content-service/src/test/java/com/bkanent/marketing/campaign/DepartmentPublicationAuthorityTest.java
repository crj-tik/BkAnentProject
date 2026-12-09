package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.BindRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Channel;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.GrantRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Operation;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.PreReviewRightRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.PreReviewUse;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.RightRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Use;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.h2.api.ErrorCode;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;
import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_PREPARE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DepartmentPublicationAuthorityTest {
    private static final long ACCOUNT = 7L;
    private static final long OTHER_ACCOUNT = 8L;
    private static final long DEPARTMENT = 81L;
    private static final long OTHER_DEPARTMENT = 82L;
    private static final long ADMIN = 10L;
    private static final long PUBLISHER = 11L;
    private static final long REVIEWER = 12L;
    private static final String BIND = "marketing.campaign.channel.bind";
    private static final String MANAGE = "marketing.campaign.publish.manage";
    private static final String REVIEW = "marketing.campaign.rights.review";
    private static final String DRAFT_WRITE = "marketing.draft.write.own";
    private static final String DRAFT_REVIEW = "marketing.draft.review.own";
    private static final String PURPOSE = "SALES_PROMOTION";
    private static final String CONTENT = "mwd-case";
    private static final String HASH = "a".repeat(64);
    private static final String IMAGE_HASH = "b".repeat(64);
    private static final String OTHER_HASH = "c".repeat(64);
    private static final String IMAGE = "3b648e15-ceb1-4d00-a375-14454bcfcc1b";
    private static final String OTHER_IMAGE = "3b648e15-ceb1-4d00-a375-14454bcfcc1c";
    private static final Use EXACT = new Use(CONTENT, 1, HASH, IMAGE, 5, IMAGE_HASH, PURPOSE);
    private static final PreReviewUse WORKING = new PreReviewUse(CONTENT, 1, HASH, PUBLISHER, IMAGE, 5, IMAGE_HASH);
    private static final String KEY = "auth-fixture";
    private static final String SERVICE = "marketing-content-service";
    private static final String PATH = "/marketing/publication/channels";
    private static final String TOKEN = "fixture-token";
    private static final byte[] BODY = new byte[0];
    private static final String NONCE = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private TransactionTemplate concurrent;
    private DepartmentPublicationAuthority authority;
    private KeyPair key;

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScripts("classpath:campaign/department-publication-authority-fixture.sql",
                        "classpath:campaign/publication-pre-review-fixture.sql").build();
        jdbc = new JdbcTemplate(database);
        var manager = new DataSourceTransactionManager(database);
        transactions = new TransactionTemplate(manager);
        concurrent = new TransactionTemplate(manager);
        concurrent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        authority = new DepartmentPublicationAuthority(jdbc, new ObjectMapper());
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?, 'XIAOHONGSHU', 'external-one', 'REAL', 1)", ACCOUNT);
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?, 'XIAOHONGSHU', 'external-two', 'REAL', 1)", OTHER_ACCOUNT);
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.shutdown();
    }

    @Test
    void onSiteLossReadGrantDoesNotOpenPublicationOrReadWhenMisbound() {
        bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        jdbc.update("UPDATE marketing_campaign_account SET platform='ON_SITE' WHERE id=?", ACCOUNT);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_PREPARE, PLAN_CONFIRM)) {
            assertThat(authority.requireLossChannel(ACCOUNT, Operation.PUBLISH).platform()).isEqualTo("ON_SITE");
            denied(authority::selectForPublication);
            denied(() -> authority.require(ACCOUNT, Operation.PUBLISH));
            jdbc.update("UPDATE marketing_campaign_account SET external_account_ref='EXTERNAL-ONE' WHERE id=?", ACCOUNT);
            denied(() -> authority.requireLossChannel(ACCOUNT, Operation.PUBLISH));
        }
    }

    @Test
    void selectionUsesOnlyOneEligibleChannelInTheSignedDirectDepartment() {
        var channel = bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        bind(OTHER_ACCOUNT, OTHER_DEPARTMENT, "external-two", "endpoint-two", 0);
        assign(OTHER_ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);

        assertThat(assertThrows(AuthzException.class, authority::selectForPublication).code())
                .isEqualTo(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        try (var ignored = signed(PUBLISHER, true, Map.of("STORE", DEPARTMENT, "BROKER", DEPARTMENT), PLAN_PREPARE)) {
            denied(authority::selectForPublication);
        }
        try (var ignored = signed(13, DEPARTMENT, PLAN_PREPARE)) {
            denied(authority::selectForPublication);
        }
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_PREPARE, PLAN_CONFIRM)) {
            assertThat(authority.selectForPublication()).isEqualTo(channel);
            denied(() -> authority.require(OTHER_ACCOUNT, Operation.PUBLISH));
        }

        bind(OTHER_ACCOUNT, DEPARTMENT, "external-two", "endpoint-two", 1);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_PREPARE)) {
            assertThat(authority.selectForPublication()).isEqualTo(channel); // old binding's grant does not count
        }
        assign(OTHER_ACCOUNT, PUBLISHER, Operation.PUBLISH, 2, true);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_PREPARE)) {
            denied(authority::selectForPublication);
            jdbc.update("UPDATE marketing_campaign_account SET data_mode='SIMULATED' WHERE id=?", OTHER_ACCOUNT);
            assertThat(authority.selectForPublication()).isEqualTo(channel);
            jdbc.update("UPDATE marketing_campaign_account SET external_account_ref='EXTERNAL-TWO', data_mode='REAL' WHERE id=?", OTHER_ACCOUNT);
            assertThat(authority.selectForPublication()).isEqualTo(channel); // case-folded account reference is not proof
            jdbc.update("UPDATE marketing_campaign_account SET active=0 WHERE id=?", ACCOUNT);
            denied(authority::selectForPublication);
        }
    }

    @Test
    void bindAndGrantAssignmentRequireExplicitAuthorityAndCurrentVersion() {
        var request = new BindRequest(DEPARTMENT, "external-one", "endpoint-one", 0);
        try (var ignored = signed(ADMIN, false, Map.of(), BIND)) {
            denied(() -> transactions.execute(status -> authority.bind(ACCOUNT, request)));
        }
        try (var ignored = signed(ADMIN, true, Map.of(), MANAGE)) {
            assertThat(assertThrows(AuthzException.class,
                    () -> transactions.execute(status -> authority.bind(ACCOUNT, request))).code())
                    .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
        }
        bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        var rebound = bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-new", 1);
        conflict(() -> assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, false));
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            denied(() -> authority.require(ACCOUNT, Operation.PUBLISH));
        }
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 2, true);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            assertThat(authority.require(ACCOUNT, Operation.PUBLISH)).isEqualTo(rebound);
        }
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 2, false);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            denied(() -> authority.require(ACCOUNT, Operation.PUBLISH));
            denied(() -> transactions.execute(status -> authority.requireForDispatch(ACCOUNT)));
        }
    }

    @Test
    void manageRightsReviewAndPublishRequireTheirOwnSignedOperationAndGrant() {
        var channel = bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        assign(ACCOUNT, PUBLISHER, Operation.MANAGE, 1, true);
        seedDraft(1, HASH, asset("5"), true);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, MANAGE, REVIEW, PLAN_CONFIRM)) {
            assertThat(authority.require(ACCOUNT, Operation.MANAGE)).isEqualTo(channel);
            denied(() -> approve(ACCOUNT, 1, EXACT));
            denied(() -> authority.require(ACCOUNT, Operation.PUBLISH));
        }
        assign(ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 1, true);
        try (var ignored = signed(REVIEWER, DEPARTMENT, MANAGE, REVIEW)) {
            assertThat(authority.require(ACCOUNT, Operation.RIGHTS_REVIEW)).isEqualTo(channel);
            denied(() -> authority.require(ACCOUNT, Operation.MANAGE));
            approve(ACCOUNT, 1, EXACT);
        }
        try (var ignored = signed(REVIEWER, DEPARTMENT, MANAGE)) {
            assertThat(assertThrows(AuthzException.class, () -> approve(ACCOUNT, 1, EXACT)).code())
                    .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    @Test
    void approvalAndLookupAreBoundToTheExactApprovedRevisionAndImageTuple() {
        var channel = bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        var other = bind(OTHER_ACCOUNT, DEPARTMENT, "external-two", "endpoint-two", 0);
        assign(ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 1, true);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        assign(OTHER_ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        seedDraft(1, HASH, asset("5"), true);
        seedDraft(2, HASH, asset("5"), false);
        seedDraft(3, HASH, asset("\"5\""), true);
        seedDraft(4, HASH, asset("5.9"), true);
        seedDraft(5, HASH, "{\"assetRefs\":{\"unexpected\":" + asset("5") + "}}", true);
        var mismatches = List.of(
                new Use("mwd-other", 1, HASH, IMAGE, 5, IMAGE_HASH, PURPOSE),
                new Use(CONTENT, 2, HASH, IMAGE, 5, IMAGE_HASH, PURPOSE),
                new Use(CONTENT, 1, OTHER_HASH, IMAGE, 5, IMAGE_HASH, PURPOSE),
                new Use(CONTENT, 1, HASH, OTHER_IMAGE, 5, IMAGE_HASH, PURPOSE),
                new Use(CONTENT, 1, HASH, IMAGE, 6, IMAGE_HASH, PURPOSE),
                new Use(CONTENT, 1, HASH, IMAGE, 5, OTHER_HASH, PURPOSE));
        String right;
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            for (Use use : mismatches) denied(() -> approve(ACCOUNT, 1, use));
            for (long revision : List.of(3L, 4L, 5L)) {
                Use use = new Use(CONTENT, revision, HASH, IMAGE, 5, IMAGE_HASH, PURPOSE);
                denied(() -> approve(ACCOUNT, 1, use));
            }
            conflict(() -> approve(ACCOUNT, 2, EXACT));
            right = approve(ACCOUNT, 1, EXACT);
        }
        assertThat(jdbc.queryForObject("SELECT approved_by FROM marketing_publication_right WHERE right_id=?", Long.class, right))
                .isEqualTo(REVIEWER);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_PREPARE, PLAN_CONFIRM)) {
            assertThat(authority.requireRight(channel, EXACT)).isEqualTo(right);
            denied(() -> authority.requireRight(other, EXACT));
            for (Use use : mismatches) denied(() -> authority.requireRight(channel, use));
            denied(() -> authority.requireRight(channel, new Use("mwd-CASE", 1, HASH, IMAGE, 5, IMAGE_HASH, PURPOSE)));
            denied(() -> authority.requireRight(channel, new Use(CONTENT, 1, HASH, IMAGE, 5, IMAGE_HASH, "CASE_STUDY")));
        }
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            assertThat(assertThrows(AuthzException.class, () -> authority.requireRight(channel, EXACT)).code())
                    .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    @Test
    void revokeIsBoundToCurrentAccountAndBindingAndDispatchNeverSubstitutes() {
        var channel = bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        bind(OTHER_ACCOUNT, DEPARTMENT, "external-two", "endpoint-two", 0);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        assign(ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 1, true);
        assign(OTHER_ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 1, true);
        seedDraft(1, HASH, asset("5"), true);
        String right;
        String replacement;
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            right = approve(ACCOUNT, 1, EXACT);
            replacement = approve(ACCOUNT, 1, EXACT);
            conflict(() -> revoke(OTHER_ACCOUNT, right));
        }
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            assertThatThrownBy(() -> authority.requireForDispatch(ACCOUNT)).isInstanceOf(IllegalTransactionStateException.class);
            transactions.executeWithoutResult(status -> {
                assertThat(authority.requireForDispatch(ACCOUNT)).isEqualTo(channel);
                authority.requireExactRightForDispatch(channel, EXACT, right);
                denied(() -> authority.requireExactRightForDispatch(channel,
                        new Use(CONTENT, 1, HASH, IMAGE, 6, IMAGE_HASH, PURPOSE), right));
            });
        }
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            revoke(ACCOUNT, right);
            conflict(() -> revoke(ACCOUNT, right));
        }
        assertThat(jdbc.queryForObject("SELECT revoked_by FROM marketing_publication_right WHERE right_id=?", Long.class, right))
                .isEqualTo(REVIEWER);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            assertThat(authority.requireRight(channel, EXACT)).isEqualTo(replacement);
            denied(() -> transactions.executeWithoutResult(status -> authority.requireExactRightForDispatch(channel, EXACT, right)));
        }
        var rebound = bind(ACCOUNT, OTHER_DEPARTMENT, "external-one", "endpoint-new", 1);
        assign(ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 2, true);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 2, true);
        try (var ignored = signed(REVIEWER, OTHER_DEPARTMENT, REVIEW)) {
            conflict(() -> revoke(ACCOUNT, replacement));
        }
        assertThat(jdbc.queryForObject("SELECT revoked_at FROM marketing_publication_right WHERE right_id=?", Object.class, replacement))
                .isNull();
        try (var ignored = signed(PUBLISHER, OTHER_DEPARTMENT, PLAN_CONFIRM)) {
            denied(() -> authority.requireRight(rebound, EXACT));
            conflict(() -> transactions.executeWithoutResult(status -> authority.requireExactRightForDispatch(channel, EXACT, replacement)));
            denied(() -> transactions.executeWithoutResult(status -> authority.requireExactRightForDispatch(rebound, EXACT, replacement)));
        }
    }

    @Test
    void dispatchHoldsAccountChannelGrantAndExactRightUntilTheCallerCommits() {
        var channel = bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        assign(ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 1, true);
        seedDraft(1, HASH, asset("5"), true);
        String right;
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            right = approve(ACCOUNT, 1, EXACT);
        }
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            transactions.executeWithoutResult(status -> {
                assertThat(authority.requireForDispatch(ACCOUNT)).isEqualTo(channel);
                authority.requireExactRightForDispatch(channel, EXACT, right);
                assertLocked("UPDATE marketing_campaign_account SET active=0 WHERE id=?", ACCOUNT);
                assertLocked("UPDATE marketing_department_channel SET binding_version=2 WHERE account_id=?", ACCOUNT);
                assertLocked("UPDATE marketing_department_channel_grant SET active=0 WHERE account_id=? AND actor_user_id=11", ACCOUNT);
                assertLocked("UPDATE marketing_publication_right SET revoked_at=CURRENT_TIMESTAMP WHERE right_id=?", right);
            });
        }
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            revoke(ACCOUNT, right);
        }
    }

    @Test
    void exactPreReviewProofRequiresApprovedSuccessorBeforeMaterializingAndRevokesTogether() {
        var channel = setupPreReview();
        String rightId = approvePreReview(1, WORKING);
        assertThat(approvePreReview(1, WORKING)).isEqualTo(rightId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_right", Integer.class)).isZero();
        try (var ignored = signed(PUBLISHER, DEPARTMENT, DRAFT_WRITE)) {
            transactions.executeWithoutResult(status -> {
                assertThat(authority.lockPreReviewTarget(ACCOUNT, 1, DRAFT_WRITE)).isEqualTo(channel);
                assertThat(authority.lockPreReviewRight(channel, WORKING, null)).isEqualTo(rightId);
            });
        }
        Use approved = new Use(CONTENT, 2, OTHER_HASH, IMAGE, 5, IMAGE_HASH, PURPOSE);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, DRAFT_REVIEW)) {
            denied(() -> transactions.executeWithoutResult(status ->
                    authority.activatePreReviewRight(channel, WORKING, rightId, 2, OTHER_HASH)));
            transactions.executeWithoutResult(status -> {
                authority.lockPreReviewTarget(ACCOUNT, 1, DRAFT_REVIEW);
                seedDraft(2, OTHER_HASH, asset("5"), true);
                jdbc.update("UPDATE marketing_workflow_draft SET current_revision=2 WHERE content_id=?", CONTENT);
                authority.activatePreReviewRight(channel, WORKING, rightId, 2, OTHER_HASH);
            });
        }
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            assertThat(authority.requireRight(channel, approved)).isEqualTo(rightId);
            denied(() -> authority.requireRight(channel, EXACT));
        }
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            revoke(ACCOUNT, rightId);
        }
        assertThat(approvePreReview(1, WORKING)).isEqualTo(rightId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_pre_review_right", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT revoked_by,revoked_at FROM marketing_publication_pre_review_right WHERE right_id=?
                """, rightId)).isEqualTo(jdbc.queryForMap("""
                SELECT revoked_by,revoked_at FROM marketing_publication_right WHERE right_id=?
                """, rightId));
        try (var ignored = signed(PUBLISHER, DEPARTMENT, DRAFT_REVIEW)) {
            denied(() -> transactions.executeWithoutResult(status -> authority.lockPreReviewRight(channel, WORKING, rightId)));
        }
        try (var ignored = signed(PUBLISHER, DEPARTMENT, PLAN_CONFIRM)) {
            denied(() -> authority.requireRight(channel, approved));
        }
        bind(OTHER_ACCOUNT, DEPARTMENT, "external-two", "endpoint-two", 0);
        assign(OTHER_ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 1, true);
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            denied(() -> approve(OTHER_ACCOUNT, 1, approved));
            assertThat(approve(ACCOUNT, 1, approved)).isNotEqualTo(rightId);
        }
    }

    @Test
    void metadataApprovalRequiresScopedReviewerOwnerExactCurrentImageAndSelectionBeforeWithdrawal() {
        var channel = setupPreReview();
        try (var ignored = signed(PUBLISHER, DEPARTMENT, DRAFT_WRITE)) {
            assertThatThrownBy(() -> transactions.execute(status -> authority.approvePreReview(ACCOUNT,
                    new PreReviewRightRequest(1, WORKING, "evidence-record"))))
                    .isInstanceOfSatisfying(AuthzException.class, error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
        }
        conflict(() -> approvePreReview(2, WORKING));
        denied(() -> approvePreReview(1, new PreReviewUse(CONTENT, 1, OTHER_HASH, PUBLISHER, IMAGE, 5, IMAGE_HASH)));
        denied(() -> approvePreReview(1, new PreReviewUse(CONTENT, 1, HASH, REVIEWER, IMAGE, 5, IMAGE_HASH)));
        denied(() -> approvePreReview(1, new PreReviewUse(CONTENT, 1, HASH, PUBLISHER, IMAGE, 4, OTHER_HASH)));
        denied(() -> approvePreReview(1, new PreReviewUse(CONTENT, 1, HASH, PUBLISHER, IMAGE, 5, OTHER_HASH)));
        jdbc.update("UPDATE marketing_draft_image_selection SET selected_at=TIMESTAMP '2026-12-03 00:00:00'");
        denied(() -> approvePreReview(1, WORKING));
        jdbc.update("UPDATE marketing_draft_image_selection SET selected_at=TIMESTAMP '2026-12-01 00:00:00'");
        String rightId = approvePreReview(1, WORKING);
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            revoke(ACCOUNT, rightId);
        }
        assertThat(approvePreReview(1, WORKING)).isEqualTo(rightId);
        assertThat(approvePreReview(1, WORKING, "second-evidence-record")).isNotEqualTo(rightId);
        try (var ignored = signed(PUBLISHER, DEPARTMENT, DRAFT_REVIEW)) {
            denied(() -> transactions.executeWithoutResult(status -> authority.lockPreReviewRight(channel, WORKING, rightId)));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_right", Integer.class)).isZero();
    }

    @Test
    void approvedOldPlanFollowsItsSignedSelectionLineageWhileOtherRevisionsCannotBorrowIt() {
        setupPreReview();
        seedDraft(2, OTHER_HASH, asset("4"), true);
        jdbc.update("""
                UPDATE marketing_workflow_draft SET current_revision=2 WHERE content_id=?
                """, CONTENT);
        jdbc.update("""
                UPDATE marketing_workflow_draft_approval SET owner_user_id=?,task_id='previous-review'
                WHERE content_id=? AND revision_no=2
                """, PUBLISHER, CONTENT);
        String originalRequest = """
                {"action":"marketing.draft.submit-with-images","kind":"REQUEST","payload":{
                    "draft":{"contentId":"%s","revision":1,"contentHash":"%s"},"selectedAssets":[%s]}}
                """.formatted(CONTENT, HASH, asset("4"));
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_task VALUES ('previous-review',?,
                    'marketing.draft.submit-with-images',?,'DONE')
                """, REVIEWER, originalRequest);
        var successorUse = new PreReviewUse(CONTENT, 2, OTHER_HASH, PUBLISHER, IMAGE, 5, IMAGE_HASH);
        denied(() -> approvePreReview(1, successorUse));
        jdbc.update("UPDATE marketing_workflow_draft_task SET owner_user_id=?", PUBLISHER);
        jdbc.update("UPDATE marketing_workflow_draft_task SET initial_request_json=?",
                originalRequest.replace(HASH, OTHER_HASH));
        denied(() -> approvePreReview(1, successorUse));
        jdbc.update("UPDATE marketing_workflow_draft_task SET initial_request_json=?", originalRequest);
        String rightId = approvePreReview(1, successorUse);
        assertThat(jdbc.queryForObject("""
                SELECT working_revision FROM marketing_publication_pre_review_right WHERE right_id=?
                """, Long.class, rightId)).isEqualTo(2L);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_draft_image_selection WHERE draft_revision_no=2
                """, Integer.class)).isZero();
    }

    private Channel setupPreReview() {
        var channel = bind(ACCOUNT, DEPARTMENT, "external-one", "endpoint-one", 0);
        assign(ACCOUNT, PUBLISHER, Operation.PUBLISH, 1, true);
        assign(ACCOUNT, REVIEWER, Operation.RIGHTS_REVIEW, 1, true);
        seedDraft(1, HASH, "{\"assetRefs\":[]}", false);
        jdbc.update("INSERT INTO marketing_workflow_draft VALUES (?,?,1)", CONTENT, PUBLISHER);
        jdbc.update("INSERT INTO marketing_draft_image_publication VALUES (?,5,?)", IMAGE, IMAGE_HASH);
        jdbc.update("""
                INSERT INTO marketing_draft_image_selection VALUES (?,1,?,4,?,?,TIMESTAMP '2026-12-01 00:00:00')
                """, CONTENT, IMAGE, OTHER_HASH, PUBLISHER);
        jdbc.update("""
                INSERT INTO marketing_publication_library_share_withdrawal VALUES (?,?,TIMESTAMP '2026-12-02 00:00:00')
                """, OTHER_IMAGE, IMAGE);
        return channel;
    }

    private String approvePreReview(long bindingVersion, PreReviewUse use) {
        return approvePreReview(bindingVersion, use, "evidence-record");
    }

    private String approvePreReview(long bindingVersion, PreReviewUse use, String evidence) {
        try (var ignored = signed(REVIEWER, DEPARTMENT, REVIEW)) {
            return transactions.execute(status -> authority.approvePreReview(ACCOUNT,
                    new PreReviewRightRequest(bindingVersion, use, evidence)));
        }
    }

    private void assertLocked(String sql, Object argument) {
        var timeout = assertThrows(QueryTimeoutException.class, () -> concurrent.executeWithoutResult(status -> {
            jdbc.execute("SET LOCK_TIMEOUT 120");
            jdbc.update(sql, argument);
        }));
        assertThat(((SQLException) timeout.getCause()).getErrorCode()).isEqualTo(ErrorCode.LOCK_TIMEOUT_1);
    }

    private Channel bind(long account, long department, String external, String endpoint, long expected) {
        try (var ignored = signed(ADMIN, true, Map.of(), BIND)) {
            return transactions.execute(status -> authority.bind(account, new BindRequest(department, external, endpoint, expected)));
        }
    }

    private void assign(long account, long user, Operation operation, long version, boolean active) {
        try (var ignored = signed(ADMIN, true, Map.of(), BIND)) {
            transactions.executeWithoutResult(status -> authority.assign(account, user, new GrantRequest(operation, version, active)));
        }
    }

    private String approve(long account, long version, Use use) {
        return transactions.execute(status -> authority.approve(account, new RightRequest(version, use, "rights-evidence")));
    }

    private void revoke(long account, String right) {
        transactions.executeWithoutResult(status -> authority.revoke(account, right));
    }

    private void seedDraft(long revision, String contentHash, String asset, boolean approved) {
        String draft = asset.startsWith("{\"assetRefs\"") ? asset : "{\"assetRefs\":[" + asset + "]}";
        jdbc.update("INSERT INTO marketing_workflow_draft_revision VALUES (?,?,?,?)", CONTENT, revision, contentHash, draft);
        if (approved) jdbc.update("""
                INSERT INTO marketing_workflow_draft_approval(approval_id,content_id,revision_no) VALUES (?,?,?)
                """, "approval-" + revision, CONTENT, revision);
    }

    private static String asset(String version) {
        return """
                {"assetId":"%s","version":%s,"contentHash":"%s"}
                """.formatted(IMAGE, version, IMAGE_HASH);
    }

    private AuthzRequestScope.Scope signed(long actor, long department, String... operations) {
        return signed(actor, false, Map.of(AuthzContract.DEPARTMENT_IDENTITY, department), operations);
    }

    // Same Ed25519 sign-and-verify path as common's AuthzRequestScopeTest, with an in-process authority key.
    private AuthzRequestScope.Scope signed(long actor, boolean admin, Map<String, Long> identities, String... operations) {
        Instant now = Instant.now();
        long issued = now.getEpochSecond();
        String actorId = Long.toString(actor);
        String digest = AuthzCanonicalHash.bodyHash(BODY);
        var binding = new RequestBinding("gateway", SERVICE, "POST", PATH, PATH, List.of(), "publication-request",
                null, null, digest, digest, NONCE, issued, issued + 60);
        var permissions = List.of(operations);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actorId, 1, 1, admin,
                AuthzOperationPolicy.requiredPermissions(permissions), null, identities, AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actorId, 1, 0, hash,
                AuthzOperationPolicy.contextOperations(permissions), SERVICE, binding.requestId(), null, null, digest,
                AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), NONCE, issued, issued + 60, issued + 300,
                identities, AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actorId, 1, 0, AuthorizationStatus.ACTIVE, hash,
                issued, issued + 30, NONCE, AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, TOKEN,
                SERVICE, "POST", PATH, null, BODY, Map.of(KEY, key.getPublic()), now);
    }

    private static void denied(Runnable work) {
        assertThat(assertThrows(CampaignDomainException.class, work::run).code()).isEqualTo(CampaignErrorCode.PERMISSION_DENIED);
    }

    private static void conflict(Runnable work) {
        assertThat(assertThrows(CampaignDomainException.class, work::run).code()).isEqualTo(CampaignErrorCode.PLAN_VERSION_CONFLICT);
    }
}
