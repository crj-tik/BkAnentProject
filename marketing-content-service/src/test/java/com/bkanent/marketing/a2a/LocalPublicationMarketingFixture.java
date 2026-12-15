package com.bkanent.marketing.a2a;

import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.CampaignHash;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Channel;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger;
import com.bkanent.marketing.campaign.DepartmentPublicationHandler;
import com.bkanent.marketing.campaign.DepartmentPublicationReviewService;
import com.bkanent.marketing.campaign.DepartmentPublicationWorkflow;
import com.bkanent.marketing.campaign.LocalImageNoticeRehearsal;
import com.bkanent.marketing.campaign.VerifiedPublicationPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Real official executor, approved-content lookup, authority, and workflow; only the channel I/O is substituted. */
@Configuration(proxyBeanMethods = false)
@Import({LocalDraftMarketingFixture.class, ApprovedPublicationContent.class, DepartmentPublicationAuthority.class,
        DepartmentPublicationDeliveryLedger.class, DepartmentPublicationHandler.class, DepartmentPublicationWorkflow.class,
        DepartmentPublicationReviewService.class})
public class LocalPublicationMarketingFixture {
    private static final String CONTENT_HASH = "a".repeat(64);
    private static final String IMAGE_HASH = "b".repeat(64);
    private static final String NEW_IMAGE_HASH = "c".repeat(64);
    private static final String NEW_CONTENT_HASH = "d".repeat(64);
    private static final String IMAGE = "12c663c5-a17b-4c67-b9d8-09ebc403a333";
    private static final String RIGHT = "70fef8ca-db9f-453e-a478-9309da43b7af";
    private static final Channel CHANNEL = new Channel(7L, 17L, "offline-user", "offline-channel", 2L, true);
    private static final Channel WAITING = new Channel(8L, 17L, "offline-waiting", "offline-waiting-channel", 2L, true);
    private static final Channel UNKNOWN = new Channel(9L, 17L, "offline-unknown", "offline-unknown-channel", 2L, true);
    private static final String TRIAD = "mwd-triad";
    private static final String SHARED_OWNER = "mwd-shared-owner";
    private static final String SHARED_MEMBER = "mwd-shared-member";
    private static final String SHARED_MEMBER_V3_RIGHT = "70fef8ca-db9f-453e-a478-9309da43b7c6";
    private static final String SHARED_MEMBER_V2_RIGHT = "70fef8ca-db9f-453e-a478-9309da43b7c4";

    private static boolean oldLoginUpgrade(Path work) {
        return Files.isRegularFile(work.getParent().resolve("native-login-image-upgrade"));
    }

    private static byte[] oldLoginPng(int rgb) throws java.io.IOException {
        var image = new java.awt.image.BufferedImage(32,32,java.awt.image.BufferedImage.TYPE_INT_RGB);
        image.setRGB(4,4,rgb);
        var bytes = new java.io.ByteArrayOutputStream();
        if (!javax.imageio.ImageIO.write(image,"png",bytes)) throw new IllegalStateException("缺 PNG");
        return bytes.toByteArray();
    }

    private static String oldLoginHash() throws java.io.IOException {
        return com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(oldLoginPng(0x221144));
    }

    @Bean
    ControlledChannel fixturePublicationChannel(JdbcTemplate jdbc, ApprovedPublicationContent approved,
            @Qualifier("rehearsalRoot") Path root, @Qualifier("rehearsalWork") Path work) throws Exception {
        if (Files.isRegularFile(work.getParent().resolve("native-prepare-fixture"))) {
            // 隔离原生库只有本条合成草稿和已明确允许的测试账号，渠道实现仍然不会发网。
            jdbc.update("""
                    INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
                    VALUES (7,'XIAOHONGSHU','offline-user','fixture.prepare','REAL',1)
                    """);
            jdbc.update("""
                    INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id)
                    VALUES ('3b648e15-ceb1-4d00-a375-14454bcfc100',41,21)
                    """);
            jdbc.update("""
                    INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
                    VALUES ('3b648e15-ceb1-4d00-a375-14454bcfc100','3b648e15-ceb1-4d00-a375-14454bcfc101',?,?,?)
                    """, IMAGE, oldLoginUpgrade(work) ? 1 : 3, oldLoginUpgrade(work) ? oldLoginHash() : IMAGE_HASH);
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
                    VALUES (?,?,?,41)
                    """, IMAGE, oldLoginUpgrade(work) ? 1 : 3, oldLoginUpgrade(work) ? oldLoginHash() : IMAGE_HASH);
            jdbc.update("""
                    INSERT INTO marketing_department_channel
                      (account_id,department_id,external_user_id,endpoint_key,binding_version,bound_by)
                    VALUES (7,17,'offline-user','offline-channel',2,1)
                    """);
            jdbc.update("""
                    INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                    VALUES (7,42,'PUBLISH',2,1)
                    """);
            seedApprovedDraft(jdbc, "mwd-publication", "", RIGHT);
            jdbc.update("""
                    UPDATE marketing_workflow_draft_task SET action_name='marketing.draft.submit-with-licensed-images',
                        initial_request_json=? WHERE task_id='draft-task'
                    """, "{\"payload\":{\"publicationTarget\":{\"accountId\":\"7\",\"bindingVersion\":2}}}");
            if (Files.isRegularFile(work.getParent().resolve("native-click-enum-proof-path"))) {
                seedApprovedDraft(jdbc, "mwd-enum-wait", "-enum-wait", "70fef8ca-db9f-453e-a478-9309da43b700");
                jdbc.update("""
                        UPDATE marketing_workflow_draft_task SET action_name='marketing.draft.submit-with-licensed-images',
                          initial_request_json=? WHERE task_id='draft-task-enum-wait'
                        """, "{\"payload\":{\"publicationTarget\":{\"accountId\":\"7\",\"bindingVersion\":2}}}");
            }
            if (oldLoginUpgrade(work)) {
                jdbc.update("""
                        INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                        VALUES (7,41,'PUBLISH',2,1)
                        """);
                seedApprovedRevision(jdbc,SHARED_OWNER,"-shared-owner","70fef8ca-db9f-453e-a478-9309da43b7c1",
                        1,CONTENT_HASH,1,oldLoginHash());
                seedApprovedRevision(jdbc,SHARED_MEMBER,"-shared-member","70fef8ca-db9f-453e-a478-9309da43b7c2",
                        1,CONTENT_HASH,1,oldLoginHash());
                setSharedMemberOwner(jdbc,"-shared-member");
            }
            com.bkanent.marketing.handoff.NativePrepareLiveReceiptFixture.start(jdbc,work.getParent());
            com.bkanent.marketing.handoff.NativePrepareLiveReceiptFixture.startExternal(jdbc,work.getParent());
            return new ControlledChannel(jdbc, approved, work);
        }
        Path migrations = root.resolve("sql/migrations");
        new ResourceDatabasePopulator(
                new FileSystemResource(migrations.resolve("20261204_campaign_department_authority.sql")),
                new FileSystemResource(migrations.resolve("20261204_marketing_publication_workflow.sql")),
                new FileSystemResource(migrations.resolve("20261215_marketing_publication_prepare_origin.sql")),
                new FileSystemResource(migrations.resolve("20261204_marketing_publication_delivery.sql")),
                new FileSystemResource(migrations.resolve("20261215_marketing_publication_click_origin.sql")),
                new FileSystemResource(migrations.resolve("20261215_marketing_publication_login_origin.sql")),
                new FileSystemResource(migrations.resolve("20261204_marketing_publication_review.sql")),
                new FileSystemResource(migrations.resolve("20261205_marketing_publication_verification.sql")),
                new FileSystemResource(migrations.resolve("20261205_marketing_publication_image_update.sql")),
                new FileSystemResource(migrations.resolve("20261209_marketing_publication_resend_origin.sql")))
                .execute(jdbc.getDataSource());
        jdbc.execute("""
                CREATE TABLE marketing_campaign_account (id BIGINT PRIMARY KEY, platform VARCHAR(32),
                  external_account_ref VARCHAR(128), data_mode VARCHAR(16), active TINYINT)
                """);
        jdbc.execute("CREATE TABLE marketing_draft_image_publication (image_uuid CHAR(36) PRIMARY KEY, image_revision BIGINT, image_hash CHAR(64))");
        jdbc.update("INSERT INTO marketing_draft_image_publication VALUES (?,?,?)", IMAGE, 3, IMAGE_HASH);
        // These are fixture facts, not actual approvals or account credentials. Author 41 is not the publisher 42.
        jdbc.update("INSERT INTO marketing_campaign_account VALUES (7,'XIAOHONGSHU','offline-user','REAL',1)");
        jdbc.update("""
                INSERT INTO marketing_department_channel
                  (account_id,department_id,external_user_id,endpoint_key,binding_version,bound_by)
                VALUES (7,17,'offline-user','offline-channel',2,1)
                """);
        jdbc.update("""
                INSERT INTO marketing_department_channel_grant (account_id,actor_user_id,operation,binding_version,assigned_by)
                VALUES (7,42,'PUBLISH',2,1)
                """);
        seedApprovedDraft(jdbc, "mwd-publication", "", RIGHT);
        jdbc.update("""
                UPDATE marketing_workflow_draft_task
                SET action_name='marketing.draft.submit-with-licensed-images',initial_request_json=?
                WHERE task_id='draft-task'
                """, """
                {"payload":{"publicationTarget":{"accountId":"7","bindingVersion":2}}}
                """);
        seedApprovedDraft(jdbc, "mwd-timeout", "-timeout", "70fef8ca-db9f-453e-a478-9309da43b7aa");
        seedApprovedDraft(jdbc, "mwd-replacement", "-original", "70fef8ca-db9f-453e-a478-9309da43b7ab");
        seedApprovedDraft(jdbc, "mwd-verification", "-verification", "70fef8ca-db9f-453e-a478-9309da43b7ad");
        seedApprovedDraft(jdbc, "mwd-followup", "-waiting", "70fef8ca-db9f-453e-a478-9309da43b7ae");
        seedApprovedDraft(jdbc, TRIAD, "-triad", "70fef8ca-db9f-453e-a478-9309da43b7b1");
        seedApprovedDraft(jdbc, TRIAD + "-negative", "-triad-negative", "70fef8ca-db9f-453e-a478-9309da43b7b2");
        for (Channel channel : java.util.List.of(WAITING, UNKNOWN)) {
            jdbc.update("INSERT INTO marketing_campaign_account VALUES (?,'XIAOHONGSHU',?,'REAL',1)",
                    channel.accountId(), channel.externalUserId());
            jdbc.update("""
                    INSERT INTO marketing_department_channel
                      (account_id,department_id,external_user_id,endpoint_key,binding_version,bound_by)
                    VALUES (?,17,?,?,2,1)
                    """, channel.accountId(), channel.externalUserId(), channel.endpointKey());
            jdbc.update("""
                    INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                    VALUES (?,?,'PUBLISH',2,1)
                    """, channel.accountId(), channel.accountId() + 35);
            for (String scheme : java.util.List.of(TRIAD, TRIAD + "-negative")) {
                seedRight(jdbc, scheme, 1, CONTENT_HASH, 3, IMAGE_HASH, channel.accountId(), java.util.UUID.randomUUID().toString());
            }
        }
        // An inconsistent rights record alone cannot change the target authorized by draft review.
        seedRight(jdbc, "mwd-publication", 1, CONTENT_HASH, 3, IMAGE_HASH, WAITING.accountId(),
                java.util.UUID.randomUUID().toString());
        if (Files.isRegularFile(work.getParent().resolve("mq-topic"))) {
            jdbc.update("""
                    INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                    VALUES (7,41,'PUBLISH',2,1)
                    """);
            seedApprovedDraft(jdbc, SHARED_OWNER, "-shared-owner", "70fef8ca-db9f-453e-a478-9309da43b7c1");
            seedApprovedDraft(jdbc, SHARED_MEMBER, "-shared-member", "70fef8ca-db9f-453e-a478-9309da43b7c2");
            setSharedMemberOwner(jdbc, "-shared-member");
        }
        return new ControlledChannel(jdbc, approved, work);
    }

    private static void seedApprovedDraft(JdbcTemplate jdbc, String contentId, String suffix, String rightId) {
        seedApprovedRevision(jdbc, contentId, suffix, rightId, 1, CONTENT_HASH, 3, IMAGE_HASH);
    }

    private static void seedApprovedRevision(JdbcTemplate jdbc, String contentId, String suffix, String rightId,
                                             long revision, String hash, long imageRevision, String imageHash) {
        String task = "draft-task" + suffix;
        String approval = "fixture-draft-approval" + suffix;
        if (revision == 1) {
            jdbc.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES (?,41,1)", contentId);
        } else {
            jdbc.update("UPDATE marketing_workflow_draft SET current_revision=? WHERE content_id=?", revision, contentId);
        }
        String snapshot = """
                {"listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},"sourceRevision":"v1","status":"ON_SALE",
                 "contentHash":"%s","observedAt":"2026-12-01T10:00:00Z","askingPrice":{"amount":"3200000.17","currency":"CNY"}}
                """.formatted(CONTENT_HASH);
        String draft = """
                {"ref":{"contentId":"%s","revision":%d,"contentHash":"%s"},"title":"Offline title",
                 "body":"Frozen offline publication copy","assetHash":"%s",
                 "assetRefs":[{"assetId":"%s","version":%d,"contentHash":"%s"}],"listingSnapshot":%s}
                """.formatted(contentId, revision, hash, imageHash, IMAGE, imageRevision, imageHash, snapshot);
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_revision
                  (content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)
                VALUES (?,?,?,?,?,CURRENT_TIMESTAMP)
                """, contentId, revision, hash, draft, snapshot);
        String run = "draft-run" + suffix;
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_task
                  (task_id,idempotency_scope,owner_user_id,run_id,session_id,workflow_id,action_name,initial_request_json,stage)
                VALUES (?,?,41,?,'draft-session',?,'marketing.draft.submit','{}','DONE')
                """, task, CampaignHash.sha256(contentId + ":" + revision), run, run);
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_audit
                  (task_id,request_message_id,event_kind,owner_user_id,approval_id,details_json,recorded_at)
                VALUES (?,'draft-decision','APPROVED',41,?,'{}',CURRENT_TIMESTAMP)
                """, task, approval);
        jdbc.update("""
                INSERT INTO marketing_workflow_draft_approval
                  (approval_id,content_id,revision_no,task_id,owner_user_id,confirmed_listing_snapshot_json,approved_at)
                VALUES (?,?,?,?,41,?,CURRENT_TIMESTAMP)
                """, approval, contentId, revision, task, snapshot);
        seedRight(jdbc, contentId, revision, hash, imageRevision, imageHash, CHANNEL.accountId(), rightId);
    }

    private static void setSharedMemberOwner(JdbcTemplate jdbc, String suffix) {
        jdbc.update("UPDATE marketing_workflow_draft SET owner_user_id=42 WHERE content_id=?", SHARED_MEMBER);
        jdbc.update("UPDATE marketing_workflow_draft_task SET owner_user_id=42 WHERE task_id=?", "draft-task" + suffix);
        jdbc.update("UPDATE marketing_workflow_draft_approval SET owner_user_id=42 WHERE task_id=?", "draft-task" + suffix);
        jdbc.update("UPDATE marketing_workflow_draft_audit SET owner_user_id=42 WHERE task_id=?", "draft-task" + suffix);
    }

    private static void seedRight(JdbcTemplate jdbc, String contentId, long revision, String hash, long imageRevision,
                                  String imageHash, long account, String rightId) {
        jdbc.update("""
                INSERT INTO marketing_publication_right
                  (right_id,account_id,binding_version,content_id,content_revision,content_hash,image_uuid,image_version,
                   image_hash,purpose,approved_by,evidence_ref)
                VALUES (?,?,2,?,?,?,?,?,?,'SALES_PROMOTION',1,'offline-rights-evidence')
                """, rightId, account, contentId, revision, hash, IMAGE, imageRevision, imageHash);
    }

    @Bean
    Runnable rehearsalBeforeRequest(ControlledChannel port, com.bkanent.marketing.draft.DraftImageLibraryService library,
                                     @Qualifier("rehearsalWork") Path work) {
        return () -> {
            try {
                if (oldLoginUpgrade(work) && Files.deleteIfExists(work.resolve("real-test-library-share"))) {
                    // 只有签名作者可共享；这里只跑域内入口，不替代线上的身份发行服务。
                    try (var ignored = authorScope(work,"/marketing/draft-images/library/"+IMAGE+"/share",new byte[0])) {
                        library.setScope(java.util.UUID.fromString(IMAGE),
                                com.bkanent.marketing.draft.DraftImageLibraryService.ShareScope.COMPANY);
                    }
                }
                if (oldLoginUpgrade(work) && Files.deleteIfExists(work.resolve("real-test-library-upgrade"))) {
                    var png = oldLoginPng(0x117733);
                    var old = new com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef(
                            java.util.UUID.fromString(IMAGE),1,oldLoginHash());
                    com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef edited;
                    try (var ignored = authorScope(work,"/marketing/draft-images/library/"+IMAGE+"/edits",png)) {
                        edited = library.saveEdited(old,png);
                    }
                    try (var ignored = authorScope(work,"/marketing/draft-images/library/"+IMAGE+"/publish",
                            edited.contentHash().getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                        if (edited.version()!=2 || !edited.imageUuid().equals(old.imageUuid())
                                || !library.publish(edited).equals(edited) || !library.publish(edited).equals(edited)) {
                            throw new IllegalStateException("正式图库未按原 UUID 只升一版");
                        }
                    }
                }
            } catch (java.io.IOException failed) {
                throw new java.io.UncheckedIOException(failed);
            } catch (com.bkanent.common.authz.AuthzException failed) {
                System.err.println("受控图库签名校验失败: " + failed.code());
                throw failed;
            }
            port.advanceFixtureRevision();
        };
    }

    private static com.bkanent.common.authz.AuthzRequestScope.Scope authorScope(Path work,String path,byte[] body)
            throws java.io.IOException {
        var now = Instant.now();
        long seconds = now.getEpochSecond();
        String issuer="fixture-auth", target="marketing-content-service", token="only-fixture-library-author";
        var crypto=new java.security.KeyPair(
                com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(Files.readString(work.getParent().resolve("authority.pub"))),
                com.bkanent.common.security.ServiceIdentityCrypto.loadPrivateKey(work.getParent().resolve("authority.pem")));
        var rights=java.util.List.of("marketing.draft.write.own");
        var identities=java.util.Map.of(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY,11L,
                com.bkanent.common.authz.AuthzContract.DEPARTMENT_IDENTITY,17L);
        var bytes=new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String digest=com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(body);
        var binding=new com.bkanent.common.authz.RequestBinding("gateway",target,"POST",path,path,
                com.bkanent.common.authz.AuthzWireCodec.parseQuery(null),java.util.UUID.randomUUID().toString(),
                null,null,digest,digest,nonce,seconds,seconds+25);
        var sign=com.bkanent.common.authz.AuthzContract.ALGORITHM;
        var snapshot=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationSnapshot(
                "41",1,1,false,rights,null,identities,sign,issuer,null),crypto.getPrivate());
        String snapshotHash=com.bkanent.common.authz.AuthzCanonicalHash.snapshotHash(snapshot);
        var context=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationContext(
                "41",1,0,snapshotHash,rights,target,binding.requestId(),null,null,digest,
                com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,
                seconds,seconds+25,seconds+30,identities,sign,issuer,null),crypto.getPrivate());
        var freshness=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness(
                "41",1,0,com.bkanent.common.authz.AuthorizationStatus.ACTIVE,snapshotHash,seconds,seconds+25,nonce,
                sign,issuer,null),crypto.getPrivate());
        return com.bkanent.common.authz.AuthzRequestScope.verifyAndOpen(
                new com.bkanent.common.authz.AuthzResponse(snapshot,context,freshness),binding,token,target,"POST",path,null,
                body,java.util.Map.of(issuer,crypto.getPublic()),now);
    }

    @Bean
    Supplier<JsonNode> publicationEvidence(JdbcTemplate jdbc, ObjectMapper json, ControlledChannel port) {
        var notices = new LocalImageNoticeRehearsal(jdbc);
        return () -> {
            var result = json.createObjectNode().put("sends", port.sends.get())
                    .put("loginChecks", port.loginChecks.get()).put("qrRequests", port.qrRequests.get());
            result.set("sendsByTarget", json.valueToTree(port.sendsByTarget));
            result.set("posts", json.valueToTree(port.posts));
            result.set("imageNotices", json.valueToTree(notices.sweep()));
            result.put("verifiedTasks", jdbc.queryForObject("SELECT COUNT(*) FROM a2a_task_owner WHERE actor_id=42", Integer.class));
            result.put("receipts", jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_workflow_receipt", Integer.class));
            var attempts = result.putArray("attempts");
            jdbc.query("""
                    SELECT a.attempt_id,a.receipt_id,a.message_id,a.actor_user_id,a.department_id,a.account_id,
                           a.binding_version,a.snapshot_hash,a.content_revision,a.status,a.attempt_version,a.external_id,
                           a.recorded_at,w.run_id,u.right_id,u.image_uuid,u.image_version
                    FROM marketing_publication_delivery_attempt a JOIN marketing_publication_workflow w ON a.task_id=w.task_id
                    LEFT JOIN marketing_publication_delivery_use u ON a.attempt_id=u.attempt_id ORDER BY w.run_id
                    """, row -> {
                attempts.addObject().put("attemptId", row.getString("attempt_id")).put("receiptId", row.getString("receipt_id"))
                        .put("messageId", row.getString("message_id")).put("actorId", row.getLong("actor_user_id"))
                        .put("departmentId", row.getLong("department_id")).put("accountId", row.getLong("account_id"))
                        .put("bindingVersion", row.getLong("binding_version")).put("snapshotHash", row.getString("snapshot_hash"))
                        .put("draftRevision", row.getLong("content_revision")).put("status", row.getString("status"))
                        .put("attemptVersion", row.getLong("attempt_version")).put("externalId", row.getString("external_id"))
                        .put("recordedAt", row.getTimestamp("recorded_at").toInstant().toString()).put("runId", row.getString("run_id"))
                        .put("rightId", row.getString("right_id")).put("imageId", row.getString("image_uuid"))
                        .put("imageVersion", row.getLong("image_version"));
            });
            var corrections = result.putArray("corrections");
            jdbc.query("""
                    SELECT c.correction_id,c.attempt_id,c.attempt_version,c.previous_status,c.decision,
                           c.operator_user_id,c.reason,c.recorded_at,r.attempt_id AS resend_id
                    FROM marketing_publication_delivery_correction c
                    LEFT JOIN marketing_publication_delivery_resend r ON r.correction_id=c.correction_id
                    ORDER BY c.correction_id
                    """, row -> {
                corrections.addObject().put("correctionId", row.getString("correction_id"))
                        .put("attemptId", row.getString("attempt_id")).put("attemptVersion", row.getLong("attempt_version"))
                        .put("previousStatus", row.getString("previous_status")).put("decision", row.getString("decision"))
                        .put("operatorUserId", row.getString("operator_user_id")).put("reason", row.getString("reason"))
                        .put("recordedAt", row.getTimestamp("recorded_at").toInstant().toString())
                        .put("resendAttemptId", row.getString("resend_id"));
            });
            var verifications = result.putArray("verifications");
            jdbc.query("""
                    SELECT verification_id,attempt_id,attempt_version,external_publish_id,operator_user_id
                    FROM marketing_publication_delivery_verification ORDER BY verification_id
                    """, row -> {
                verifications.addObject().put("verificationId", row.getString("verification_id"))
                        .put("attemptId", row.getString("attempt_id")).put("attemptVersion", row.getLong("attempt_version"))
                        .put("externalPublishId", row.getString("external_publish_id"))
                        .put("operatorUserId", row.getString("operator_user_id"));
            });
            return result;
        };
    }

    /** No SDK or channel client: the test controls only a local login bit and a local timeout bit. */
    static final class ControlledChannel implements VerifiedPublicationPort.Delivery {
        private final JdbcTemplate jdbc;
        private final ApprovedPublicationContent approved;
        private final Path work;
        private final AtomicInteger loginChecks = new AtomicInteger();
        private final AtomicInteger qrRequests = new AtomicInteger();
        private final AtomicInteger sends = new AtomicInteger();
        private final java.util.Map<String, Integer> sendsByTarget = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.Map<String, JsonNode> posts = new java.util.concurrent.ConcurrentHashMap<>();

        ControlledChannel(JdbcTemplate jdbc, ApprovedPublicationContent approved, Path work) {
            this.jdbc = jdbc;
            this.approved = approved;
            this.work = work;
        }

        void advanceFixtureRevision() {
            try {
                // 只在签名联验中推进合成图库事实；图库发布、草稿终审和营销用权是三步。
                if (Files.deleteIfExists(work.resolve("advance-shared-mq-image"))) {
                    jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=4,image_hash=? WHERE image_uuid=?",
                            NEW_IMAGE_HASH, IMAGE);
                    jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,4,?)",
                            IMAGE, NEW_IMAGE_HASH);
                }
                if (Files.deleteIfExists(work.resolve("approve-shared-mq-v2"))) {
                    seedApprovedRevision(jdbc, SHARED_OWNER, "-shared-owner-v2", "70fef8ca-db9f-453e-a478-9309da43b7c3",
                            2, NEW_CONTENT_HASH, 4, NEW_IMAGE_HASH);
                    seedApprovedRevision(jdbc, SHARED_MEMBER, "-shared-member-v2", SHARED_MEMBER_V2_RIGHT,
                            2, NEW_CONTENT_HASH, 4, NEW_IMAGE_HASH);
                    setSharedMemberOwner(jdbc, "-shared-member-v2");
                }
                if (Files.deleteIfExists(work.resolve("advance-shared-mq-v3"))) {
                    String imageHash = "e".repeat(64);
                    String draftHash = "f".repeat(64);
                    jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=5,image_hash=? WHERE image_uuid=?",
                            imageHash, IMAGE);
                    jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,5,?)",
                            IMAGE, imageHash);
                    seedApprovedRevision(jdbc, SHARED_OWNER, "-shared-owner-v3", "70fef8ca-db9f-453e-a478-9309da43b7c5",
                            3, draftHash, 5, imageHash);
                    seedApprovedRevision(jdbc, SHARED_MEMBER, "-shared-member-v3", SHARED_MEMBER_V3_RIGHT,
                            3, draftHash, 5, imageHash);
                    setSharedMemberOwner(jdbc, "-shared-member-v3");
                }
                if (Files.deleteIfExists(work.resolve("revoke-shared-mq-right"))) {
                    jdbc.update("UPDATE marketing_publication_right SET revoked_at=CURRENT_TIMESTAMP,revoked_by=1 WHERE right_id=?",
                            SHARED_MEMBER_V3_RIGHT);
                }
                if (!Files.deleteIfExists(work.resolve("advance-approved-revision"))) return;
            } catch (java.io.IOException failure) {
                throw new AssertionError("Could not read fixture revision command", failure);
            }
            jdbc.update("UPDATE marketing_publication_workflow SET expires_ms=? WHERE run_id=? AND stage='DONE'",
                    1L, "offline-replace-origin");
            jdbc.update("UPDATE marketing_draft_image_publication SET image_revision=?,image_hash=? WHERE image_uuid=?",
                    4, NEW_IMAGE_HASH, IMAGE);
            jdbc.update("INSERT INTO marketing_publication_image_upgrade(image_uuid,image_revision,image_hash) VALUES (?,4,?)",
                    IMAGE, NEW_IMAGE_HASH);
            seedApprovedRevision(jdbc, "mwd-replacement", "-successor", "70fef8ca-db9f-453e-a478-9309da43b7ac",
                    2, NEW_CONTENT_HASH, 4, NEW_IMAGE_HASH);
            seedApprovedRevision(jdbc, "mwd-followup", "-waiting-successor", "70fef8ca-db9f-453e-a478-9309da43b7a9",
                    2, NEW_CONTENT_HASH, 4, NEW_IMAGE_HASH);
            for (String scheme : java.util.List.of(TRIAD, TRIAD + "-negative")) {
                seedApprovedRevision(jdbc, scheme, "-" + scheme + "-v2", java.util.UUID.randomUUID().toString(),
                        2, NEW_CONTENT_HASH, 4, NEW_IMAGE_HASH);
                for (Channel channel : java.util.List.of(WAITING, UNKNOWN)) {
                    seedRight(jdbc, scheme, 2, NEW_CONTENT_HASH, 4, NEW_IMAGE_HASH, channel.accountId(), java.util.UUID.randomUUID().toString());
                }
            }
        }

        @Override public PreparedContent resolveApprovedContent(JsonNode ref, Channel channel) {
            requireFixtureAccount(channel);
            return approved.find(ref, channel);
        }

        @Override public LoginState login(Channel channel) {
            requireFixtureAccount(channel);
            loginChecks.incrementAndGet();
            return Files.isRegularFile(work.resolve("channel-ready")) ? LoginState.READY : LoginState.SIGNED_OUT;
        }

        @Override public LoginReference loginReference(Channel channel, long actor, long expiresMs) {
            requireFixtureAccount(channel);
            if (actor != channel.accountId() + 35 && !(oldLoginUpgrade(work) && channel.accountId()==7L && actor==41L))
                throw new AssertionError("Unexpected QR viewer");
            qrRequests.incrementAndGet();
            return new LoginReference("offline-opaque-qr", Math.min(expiresMs, Instant.now().plusSeconds(120).toEpochMilli()));
        }

        @Override public DeliveryResult publish(Channel channel, PreparedContent content, Instant deadline) {
            requireFixtureAccount(channel);
            if (!Files.isRegularFile(work.resolve("channel-ready")) || !Instant.now().isBefore(deadline)
                    || !"Frozen offline publication copy".equals(content.approvedDraft().at("/draft/body").asText())
                    || content.uses().size() != 1 || !IMAGE.equals(content.uses().get(0).imageUuid())) {
                throw new AssertionError("Delivery did not receive the frozen, verified fixture data");
            }
            // Read through a separate connection, not Spring's dispatch transaction, to prove the claim was committed first.
            try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE status='CLAIMED'")) {
                if (!rows.next() || rows.getInt(1) != 1) throw new AssertionError("Expected one committed claim before delivery");
            } catch (SQLException failure) {
                throw new AssertionError("Could not verify committed claim", failure);
            }
            int call = sends.incrementAndGet();
            sendsByTarget.merge(Long.toString(channel.accountId()), 1, Integer::sum);
            boolean timedOut = Files.isRegularFile(work.resolve("channel-timeout"));
            String postId = "offline-post-" + call;
            if (!timedOut || Files.isRegularFile(work.resolve("channel-posted-before-timeout"))) {
                posts.put(postId, content.approvedDraft().path("draft").deepCopy());
            }
            if (timedOut) throw new IllegalStateException(new SocketTimeoutException("synthetic channel timeout"));
            return new DeliveryResult(DeliveryStatus.SUCCEEDED, postId);
        }

        private static void requireFixtureAccount(Channel channel) {
            if (!java.util.List.of(CHANNEL, WAITING, UNKNOWN).contains(channel)) {
                throw new AssertionError("Unexpected publication account binding");
            }
        }
    }
}
