package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Facts;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Key;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.RightUse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.KeyPairGenerator;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PublicationImageUpdateLegacyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONTENT = "mwd-legacy";
    private static final String IMAGE = "3b648e15-ceb1-4d00-a375-14454bcfcc1b";
    private static final String RIGHT = "3b648e15-ceb1-4d00-a375-14454bcfcc1c";
    private static final String ORIGINAL = "a".repeat(64);
    private static final String UPDATED = "b".repeat(64);
    private static final Instant APPROVED = Instant.parse("2026-12-01T01:23:45.123456Z");
    private static final long ACTOR = 41;
    private static final long DEPARTMENT = 17;
    private static final long ACCOUNT = 8;
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;
    private PublicationImageUpdates updates;
    private ObjectNode approvedDraft;

    @BeforeEach
    void setup() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScripts("classpath:campaign/department-publication-authority-fixture.sql",
                        "classpath:campaign/publication-workflow-fixture.sql", "classpath:campaign/publication-image-update-fixture.sql")
                .build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("SET MODE MySQL");
        DepartmentPublicationDeliveryLedgerTest.loadSchema(database);
        jdbc.execute("ALTER TABLE marketing_workflow_draft_approval ADD approved_at TIMESTAMP(6) NOT NULL");
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,'XIAOHONGSHU','fixture','REAL',1)", ACCOUNT);
        jdbc.update("""
                INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                VALUES (?,?,'fixture','fixture',1)
                """, ACCOUNT, DEPARTMENT);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                VALUES (?,?,'PUBLISH',1,1),(?,?,'PUBLISH',1,1)
                """, ACCOUNT, ACTOR, ACCOUNT, ACTOR + 1);
        jdbc.update("INSERT INTO marketing_draft_image_publication VALUES (?,2,?)", IMAGE, UPDATED);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade VALUES (?,2,?)", IMAGE, UPDATED);
        approvedDraft = approvedDraft();
        jdbc.update("INSERT INTO marketing_workflow_draft_revision VALUES (?,1,?,?)", CONTENT, contentHash(),
                approvedDraft.path("draft").toString());
        jdbc.update("INSERT INTO marketing_workflow_draft_approval VALUES ('approval-legacy',?,1,?)", CONTENT, Timestamp.from(APPROVED));
        updates = new PublicationImageUpdates(jdbc);
    }

    @AfterEach
    void close() {
        if (database != null) database.shutdown();
    }

    @Test
    void listsAndPreparesOwnedFrozenPlansWithoutRewritingOriginals() throws Exception {
        var confirm = freeze("confirm", 1, Long.toString(DEPARTMENT));
        var login = freeze("login", 1, Long.toString(DEPARTMENT));
        var expired = freeze("expired", 1, Long.toString(DEPARTMENT), 1);
        save("confirm", "WAITING_CONFIRM", confirm);
        save("login", "WAITING_LOGIN", login);
        save("expired", "WAITING_CONFIRM", expired, 1);

        assertThat(listedBy(ACTOR, DEPARTMENT)).containsExactly("confirm", "login", "expired");
        assertThat(listedBy(ACTOR + 1, DEPARTMENT)).isEmpty();
        assertThat(listedBy(ACTOR, DEPARTMENT + 1)).isEmpty();
        for (String task : List.of("confirm", "expired", "login")) {
            assertThat(updates.forPreparation(task, ACTOR, DEPARTMENT, nextDraft())).singleElement().satisfies(source -> {
                assertThat(source.item().contentHash()).isEqualTo(contentHash());
                assertThat(source.item().accountId()).isEqualTo(Long.toString(ACCOUNT));
                assertThat(source.bindingVersion()).isOne();
                assertThat(source.item().imageVersion()).isOne();
                assertThat(source.item().currentImageVersion()).isEqualTo(2);
                assertThat(source.currentImageHash()).isEqualTo(UPDATED);
            });
        }
        denied("login", ACTOR + 1, DEPARTMENT, nextDraft());
        denied("login", ACTOR, DEPARTMENT + 1, nextDraft());
        denied("login", ACTOR, DEPARTMENT, nextDraft().put("revision", 1));
        denied("login", ACTOR, DEPARTMENT, nextDraft().put("contentId", "mwd-elsewhere"));
        assertThat(jdbc.queryForList("SELECT frozen_state_json FROM marketing_publication_workflow ORDER BY task_id", String.class))
                .containsExactly(confirm.toString(), expired.toString(), login.toString());
        assertThat(jdbc.queryForList("SELECT result_json FROM marketing_publication_workflow_receipt", String.class)).containsOnly("{}");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_plan_image_ref", Integer.class)).isZero();
    }

    @Test
    void rejectsMissingBindingClearedStateReboundAccountAndFabricatedSnapshots() throws Exception {
        var noBinding = freeze("no-binding", 1, Long.toString(DEPARTMENT));
        noBinding.remove("bindingVersion");
        save("no-binding", "WAITING_CONFIRM", noBinding);
        save("retired", "DONE", null);
        // Even a receipt with a complete public plan cannot recover the private binding.
        jdbc.update("UPDATE marketing_publication_workflow_receipt SET result_json=? WHERE task_id='retired'",
                noBinding.path("view").toString());
        save("rebound", "WAITING_CONFIRM", freeze("rebound", 2, Long.toString(DEPARTMENT)));
        save("other-dept", "WAITING_CONFIRM", freeze("other-dept", 1, Long.toString(DEPARTMENT + 1)));
        var tampered = freeze("tampered", 1, Long.toString(DEPARTMENT));
        ((ObjectNode) tampered.at("/view/ref")).put("snapshotHash", ORIGINAL);
        save("tampered", "WAITING_CONFIRM", tampered);
        var falseApproval = freeze("false-approval", 1, Long.toString(DEPARTMENT));
        ((ObjectNode) falseApproval.at("/view/approvedDraft")).put("approvalId", "different-approval");
        seal(falseApproval, APPROVED.toEpochMilli());
        save("false-approval", "WAITING_CONFIRM", falseApproval);
        var malformed = freeze("malformed", 1, Long.toString(DEPARTMENT));
        save("malformed", "WAITING_CONFIRM", malformed);
        jdbc.update("UPDATE marketing_publication_workflow SET frozen_state_json=? WHERE task_id='malformed'", malformed + "{}{}");
        assertThat(listedBy(ACTOR, DEPARTMENT)).isEmpty();
        for (String task : List.of("no-binding", "retired", "rebound", "other-dept", "tampered", "false-approval", "malformed")) {
            denied(task, ACTOR, DEPARTMENT, nextDraft());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_plan_image_ref", Integer.class)).isZero();
    }

    @Test
    void doesNotBypassAnAttemptOrAnActiveDurableSuccessorForTheSameTarget() throws Exception {
        var legacy = freeze("legacy", 1, Long.toString(DEPARTMENT));
        save("legacy", "WAITING_CONFIRM", legacy);
        var successor = freeze("successor", 1, Long.toString(DEPARTMENT));
        ((ObjectNode) successor.at("/view/approvedDraft/draft/assetRefs/0")).put("version", 2).put("contentHash", UPDATED);
        save("successor", "WAITING_CONFIRM", successor, System.currentTimeMillis() + 60_000);
        new PublicationImageUpdateSource(jdbc).recordFrozenPlan("successor", ACTOR, successor);
        assertThat(listedBy(ACTOR, DEPARTMENT)).isEmpty();
        denied("legacy", ACTOR, DEPARTMENT, nextDraft());
        jdbc.update("UPDATE marketing_publication_workflow SET stage='DONE' WHERE task_id='successor'");
        assertThat(listedBy(ACTOR, DEPARTMENT)).containsExactly("legacy");

        var key = new Key("some-other-run", "clicked");
        var facts = new Facts(ACTOR + 1, DEPARTMENT, ACCOUNT, 1, "XIAOHONGSHU", "other-plan", 1, ORIGINAL,
                CONTENT, 1, contentHash(), List.of(new RightUse(RIGHT, IMAGE, 1, ORIGINAL, "SALES_PROMOTION")));
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        var ledger = new DepartmentPublicationDeliveryLedger(jdbc);
        transaction.executeWithoutResult(status -> ledger.createOrRead(key, facts));
        assertThat(listedBy(ACTOR, DEPARTMENT)).isEmpty();
        denied("legacy", ACTOR, DEPARTMENT, nextDraft());
        assertThat(ledger.find(key)).isPresent();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_plan_image_ref", Integer.class)).isOne();
    }

    @Test
    void threeVersionsOnlyOfferTheLatestIndexedPlanWithoutChangingReceipts() throws Exception {
        var source = new PublicationImageUpdateSource(jdbc);
        var first = freeze("v1-plan", 1, Long.toString(DEPARTMENT));
        save("v1-plan", "DONE", first);
        source.recordFrozenPlan("v1-plan", ACTOR, first);
        var legacy = freeze("historic", 1, Long.toString(DEPARTMENT));
        save("historic", "WAITING_LOGIN", legacy);
        assertThat(listedBy(ACTOR, DEPARTMENT)).containsExactly("v1-plan", "historic");

        var second = freeze("v2-plan", 1, Long.toString(DEPARTMENT));
        ((ObjectNode) second.at("/view/approvedDraft/draft/ref")).put("revision", 2).put("contentHash", UPDATED);
        ((ObjectNode) second.at("/view/approvedDraft/draft/assetRefs/0")).put("version", 2).put("contentHash", UPDATED);
        long liveUntil = System.currentTimeMillis() + 60_000;
        save("v2-plan", "WAITING_CONFIRM", second, liveUntil);
        source.recordFrozenPlan("v2-plan", ACTOR, second);
        assertThat(listedBy(ACTOR, DEPARTMENT)).isEmpty();
        save("v2-duplicate", "WAITING_CONFIRM", second, liveUntil);
        source.recordFrozenPlan("v2-duplicate", ACTOR, second);
        String v3 = "c".repeat(64);
        jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=3,image_hash=? WHERE image_uuid=?", v3, IMAGE);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade VALUES (?,3,?)", IMAGE, v3);

        var next = nextDraft().put("revision", 3).put("contentHash", v3);
        assertThat(listedBy(ACTOR, DEPARTMENT)).containsExactly("v2-duplicate");
        assertThat(listedBy(ACTOR, DEPARTMENT)).containsExactly("v2-duplicate");
        denied("historic", ACTOR, DEPARTMENT, next);
        denied("v1-plan", ACTOR, DEPARTMENT, next);
        denied("v2-plan", ACTOR, DEPARTMENT, next);
        assertThat(updates.forPreparation("v2-duplicate", ACTOR, DEPARTMENT, next)).singleElement().satisfies(row -> {
            assertThat(row.item().contentRevision()).isEqualTo(2);
            assertThat(row.item().imageVersion()).isEqualTo(2);
            assertThat(row.item().currentImageVersion()).isEqualTo(3);
            assertThat(row.currentImageHash()).isEqualTo(v3);
        });
        assertThat(jdbc.queryForList("SELECT result_json FROM marketing_publication_workflow_receipt", String.class)).containsExactly("{}", "{}", "{}", "{}");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_plan_image_ref", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
    }

    @Test
    void canonicalTaskRetainsAllItsChangedImagesAndDoesNotMergeDifferentPublishers() throws Exception {
        var source = new PublicationImageUpdateSource(jdbc);
        var other = "3b648e15-ceb1-4d00-a375-14454bcfcc1e";
        jdbc.update("INSERT INTO marketing_draft_image_publication VALUES (?,2,?)", other, UPDATED);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade VALUES (?,2,?)", other, UPDATED);
        var frozen = freeze("multi", 1, Long.toString(DEPARTMENT));
        ((ArrayNode) frozen.at("/view/approvedDraft/draft/assetRefs"))
                .addObject().put("assetId", other).put("version", 1).put("contentHash", ORIGINAL);
        source.recordFrozenPlan("a-multi", ACTOR, frozen);
        source.recordFrozenPlan("z-multi-duplicate", ACTOR, frozen);
        source.recordFrozenPlan("member-multi", ACTOR + 1, frozen);

        var author = updates.forPreparation("a-multi", ACTOR, DEPARTMENT, nextDraft());
        var member = updates.forPreparation("member-multi", ACTOR + 1, DEPARTMENT, nextDraft());
        assertThat(author).extracting(row -> row.item().imageUuid()).containsExactly(IMAGE, other);
        assertThat(member).extracting(row -> row.item().imageUuid()).containsExactly(IMAGE, other);
        assertThat(listedBy(ACTOR, DEPARTMENT)).containsExactly("a-multi", "a-multi");
        assertThat(listedBy(ACTOR + 1, DEPARTMENT)).containsExactly("member-multi", "member-multi");
        denied("z-multi-duplicate", ACTOR, DEPARTMENT, nextDraft());
        denied("member-multi", ACTOR, DEPARTMENT, nextDraft());
    }

    @Test
    void studioWindowDoesNotLimitLookupOfAnExactTask() throws Exception {
        save("older", "WAITING_CONFIRM", freeze("older", 1, Long.toString(DEPARTMENT), 1), 1);
        for (int i = 0; i < 100; i++) {
            jdbc.update("INSERT INTO marketing_publication_workflow VALUES (?,?,?,?,?,'WAITING_CONFIRM','{}',NULL,?)",
                    "recent-" + i, ACTOR, DEPARTMENT, "recent-run-" + i, "session", 2);
        }
        assertThat(listedBy(ACTOR, DEPARTMENT)).isEmpty();
        assertThat(updates.forPreparation("older", ACTOR, DEPARTMENT, nextDraft())).hasSize(1);
    }

    @Test
    void pagedDiscoveryWalksBothRawBudgetsWithoutChangingTheLegacyArray() throws Exception {
        // 旧顺序排前一百条均不合格，新顺序也刻意把唯一有效项放在后面。
        save("z-older", "WAITING_CONFIRM", freeze("z-older", 1, Long.toString(DEPARTMENT), 1), 1);
        for (int i = 0; i < 100; i++) {
            jdbc.update("INSERT INTO marketing_publication_workflow VALUES (?,?,?,?,?,'WAITING_CONFIRM','{}',NULL,?)",
                    "bad-" + i, ACTOR, DEPARTMENT, "bad-run-" + i, "session", 2);
        }
        var index = new PublicationImageUpdateSource(jdbc);
        for (int i = 0; i < 64; i++) {
            var ineligible = freeze("ineligible-" + i, 1, Long.toString(DEPARTMENT));
            ((ObjectNode) ineligible.at("/view/approvedDraft/draft/ref")).put("contentId", "mwd-ineligible-" + i);
            ((ObjectNode) ineligible.at("/view/approvedDraft/draft/assetRefs/0")).put("assetId", "ffffffff-ffff-ffff-ffff-ffffffffffff");
            index.recordFrozenPlan("a-index-" + i, ACTOR, ineligible);
        }
        var orphan = freeze("z-indexed", 1, Long.toString(DEPARTMENT));
        ((ObjectNode) orphan.at("/view/approvedDraft/draft/ref")).put("contentId", "mwd-indexed-only");
        index.recordFrozenPlan("z-indexed", ACTOR, orphan);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow WHERE task_id='z-indexed'", Integer.class)).isZero();
        assertThat(listedBy(ACTOR, DEPARTMENT)).containsExactly("z-indexed");

        var beginning = pageBy(ACTOR, DEPARTMENT, 2, null);
        assertThat(beginning.items()).isEmpty();
        assertThat(beginning.nextCursor()).isNotBlank();
        var afterFirstScan = pageBy(ACTOR, DEPARTMENT, 2, beginning.nextCursor());
        assertThat(afterFirstScan.items()).extracting(PublicationImageUpdates.Item::taskId).containsExactly("z-indexed");
        assertThat(afterFirstScan.nextCursor()).isNotBlank();
        assertThat(pageBy(ACTOR, DEPARTMENT, 2, beginning.nextCursor())).isEqualTo(afterFirstScan);
        var seen = new java.util.ArrayList<String>();
        var next = afterFirstScan.nextCursor();
        var cursors = new java.util.HashSet<String>();
        int emptyPages = 0;
        while (next != null) {
            assertThat(cursors.add(next)).isTrue();
            assertThat(cursors.size()).isLessThan(8);
            var page = pageBy(ACTOR, DEPARTMENT, 2, next);
            if (page.items().isEmpty()) emptyPages++;
            page.items().stream().map(PublicationImageUpdates.Item::taskId).forEach(seen::add);
            next = page.nextCursor();
        }
        assertThat(emptyPages).isPositive();
        assertThat(seen).containsExactly("z-older");
        assertThat(updates.forPreparation("z-older", ACTOR, DEPARTMENT, nextDraft())).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_plan_image_ref", Integer.class)).isEqualTo(65);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_image_notice", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
    }

    @Test
    void oneLegacyTaskCanContinueWithinItsImagesButTheReadIsAlwaysScoped() throws Exception {
        var other = "3b648e15-ceb1-4d00-a375-14454bcfcc1e";
        jdbc.update("INSERT INTO marketing_draft_image_publication VALUES (?,2,?)", other, UPDATED);
        jdbc.update("INSERT INTO marketing_publication_image_upgrade VALUES (?,2,?)", other, UPDATED);
        var draft = (ObjectNode) approvedDraft.path("draft");
        ((ArrayNode) draft.path("assetRefs")).addObject().put("assetId", other).put("version", 1).put("contentHash", ORIGINAL);
        var unsigned = draft.deepCopy();
        unsigned.remove("ref");
        ((ObjectNode) draft.path("ref")).put("contentHash", CampaignHash.sha256(CampaignHash.canonicalJson(JSON.convertValue(unsigned, Map.class), JSON)));
        jdbc.update("UPDATE marketing_workflow_draft_revision SET content_hash=?,draft_json=? WHERE content_id=?", contentHash(), draft.toString(), CONTENT);
        var multi = freeze("multi", 1, Long.toString(DEPARTMENT));
        ((ArrayNode) multi.path("rightIds")).add("3b648e15-ceb1-4d00-a375-14454bcfcc1d");
        seal(multi, APPROVED.toEpochMilli());
        save("multi", "WAITING_LOGIN", multi);
        var first = pageBy(ACTOR, DEPARTMENT, 1, null);
        assertThat(first.items()).extracting(PublicationImageUpdates.Item::imageUuid).containsExactly(IMAGE);
        assertThat(first.nextCursor()).isNotBlank();
        var second = pageBy(ACTOR, DEPARTMENT, 1, first.nextCursor());
        assertThat(second.items()).extracting(PublicationImageUpdates.Item::imageUuid).containsExactly(other);
        assertThat(second.nextCursor()).isNull();
        assertThat(pageBy(ACTOR, DEPARTMENT, 1, first.nextCursor())).isEqualTo(second);
        invalid(() -> pageBy(ACTOR + 1, DEPARTMENT, 1, first.nextCursor()));
        invalid(() -> pageBy(ACTOR, DEPARTMENT + 1, 1, first.nextCursor()));
        invalid(() -> pageBy(ACTOR, DEPARTMENT, 2, first.nextCursor()));
        invalid(() -> pageBy(ACTOR, DEPARTMENT, 1, first.nextCursor() + "="));
        invalid(() -> inScope(ACTOR, DEPARTMENT, 2, 0, () -> updates.forCurrentPublisherPage(1, first.nextCursor())));
        invalid(() -> inScope(ACTOR, DEPARTMENT, 1, 1, () -> updates.forCurrentPublisherPage(1, first.nextCursor())));
        jdbc.update("UPDATE marketing_department_channel_grant SET active=0 WHERE actor_user_id=?", ACTOR);
        assertThat(pageBy(ACTOR, DEPARTMENT, 1, first.nextCursor()).items()).isEmpty();
        assertThat(jdbc.queryForList("SELECT frozen_state_json FROM marketing_publication_workflow", String.class)).containsExactly(multi.toString());
        assertThat(jdbc.queryForList("SELECT result_json FROM marketing_publication_workflow_receipt", String.class)).containsExactly("{}");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt", Integer.class)).isZero();
    }

    @Test
    void actualControllerKeepsTheOldArrayAndOnlyExplicitPaginationReturnsAnObject() throws Exception {
        save("legacy", "WAITING_CONFIRM", freeze("legacy", 1, Long.toString(DEPARTMENT)));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new PublicationImageUpdateController(updates)).build();
        inScope(ACTOR, DEPARTMENT, 1, 0, () -> {
            mvc.perform(get("/marketing/publication/image-updates"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].taskId").value("legacy"));
            mvc.perform(get("/marketing/publication/image-updates").param("limit", "1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].taskId").value("legacy"))
                    .andExpect(jsonPath("$.data.nextCursor").doesNotExist());
            return null;
        });
    }

    private PublicationImageUpdates.Page pageBy(long actor, long department, int limit, String cursor) throws Exception {
        return inScope(actor, department, 1, 0, () -> updates.forCurrentPublisherPage(limit, cursor));
    }

    private static void invalid(org.junit.jupiter.api.function.Executable call) {
        assertThat(assertThrows(AuthzException.class, call).code()).isEqualTo(AuthzErrorCode.INVALID_ARGUMENT);
    }

    private void denied(String task, long actor, long department, JsonNode ref) {
        assertThat(assertThrows(CampaignDomainException.class, () -> updates.forPreparation(task, actor, department, ref)).code())
                .isEqualTo(CampaignErrorCode.PERMISSION_DENIED);
    }

    private ObjectNode approvedDraft() {
        var draft = JSON.createObjectNode().put("title", "Reviewed title").put("body", "Reviewed body").put("assetHash", ORIGINAL);
        draft.putObject("listingSnapshot").put("contentHash", ORIGINAL);
        draft.putArray("assetRefs").addObject().put("assetId", IMAGE).put("version", 1).put("contentHash", ORIGINAL);
        var hash = CampaignHash.sha256(CampaignHash.canonicalJson(JSON.convertValue(draft, Map.class), JSON));
        draft.putObject("ref").put("contentId", CONTENT).put("revision", 1).put("contentHash", hash);
        return JSON.createObjectNode().put("approvalId", "approval-legacy").put("approvedAt", APPROVED.toString()).set("draft", draft);
    }

    private String contentHash() { return approvedDraft.at("/draft/ref/contentHash").textValue(); }

    private ObjectNode nextDraft() {
        return JSON.createObjectNode().put("contentId", CONTENT).put("revision", 2).put("contentHash", UPDATED);
    }

    private ObjectNode freeze(String planId, long binding, String department) {
        return freeze(planId, binding, department, APPROVED.toEpochMilli());
    }

    private ObjectNode freeze(String planId, long binding, String department, long deadline) {
        var frozen = JSON.createObjectNode().put("bindingVersion", binding);
        var view = frozen.putObject("view");
        view.putObject("ref").put("planId", "plan-" + planId).put("planVersion", 1);
        view.putObject("target").put("platform", "XIAOHONGSHU").put("accountId", Long.toString(ACCOUNT)).put("departmentId", department)
                .put("accountDisplayName", "XIAOHONGSHU " + ACCOUNT);
        view.set("approvedDraft", approvedDraft.deepCopy());
        frozen.putArray("rightIds").add(RIGHT);
        seal(frozen, deadline);
        return frozen;
    }

    private static void seal(ObjectNode frozen, long deadline) {
        var plan = (ObjectNode) frozen.path("view").deepCopy();
        ((ObjectNode) plan.path("ref")).remove("snapshotHash");
        var snapshot = JSON.createObjectNode().put("bindingVersion", frozen.path("bindingVersion").longValue()).put("expiresMs", deadline);
        snapshot.set("plan", plan);
        snapshot.set("rights", frozen.path("rightIds"));
        ((ObjectNode) frozen.at("/view/ref")).put("snapshotHash",
                CampaignHash.sha256(CampaignHash.canonicalJson(JSON.convertValue(snapshot, Map.class), JSON)));
    }

    private void save(String task, String stage, ObjectNode frozen) {
        save(task, stage, frozen, APPROVED.toEpochMilli());
    }

    private void save(String task, String stage, ObjectNode frozen, long expiresMs) {
        jdbc.update("INSERT INTO marketing_publication_workflow VALUES (?,?,?,?,?,?,?,NULL,?)",
                task, ACTOR, DEPARTMENT, "run-" + task, "private-session", stage,
                frozen == null ? null : frozen.toString(), frozen == null ? null : expiresMs);
        jdbc.update("INSERT INTO marketing_publication_workflow_receipt VALUES (?,? ,?,'{}')", task, task, ORIGINAL);
    }

    private List<String> listedBy(long actor, long department) throws Exception {
        return inScope(actor, department, 1, 0, () -> updates.forCurrentPublisher().stream().map(PublicationImageUpdates.Item::taskId).toList());
    }

    @FunctionalInterface
    private interface Checked<T> { T run() throws Exception; }

    private <T> T inScope(long actor, long department, long revision, long epoch, Checked<T> operation) throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        long now = Instant.now().getEpochSecond();
        String id = Long.toString(actor);
        String service = "marketing-content-service";
        String keyId = "legacy-test";
        String nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var operations = List.of(PLAN_CONFIRM);
        var identities = Map.of(AuthzContract.DEPARTMENT_IDENTITY, department);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(id, revision, 1, false,
                AuthzOperationPolicy.requiredPermissions(operations), null, identities, AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(id, revision, epoch, hash, AuthzOperationPolicy.contextOperations(operations),
                service, "request", null, null, ORIGINAL, UPDATED, nonce, now, now + 60, now + 300,
                identities, AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(id, revision, epoch, AuthorizationStatus.ACTIVE, hash, now, now + 30,
                nonce, AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(new AuthzResponse(snapshot, context, freshness),
                service, Map.of(keyId, key.getPublic()), Instant.now())) {
            return operation.run();
        }
    }
}
