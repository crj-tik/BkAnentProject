import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HexFormat;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedConvertedCaseRightsLedger {
    public static void main(String[] args) throws Exception {
        var expected = new ObjectMapper().readTree(Path.of(args[1]).toFile());
        try (var db = DriverManager.getConnection(args[0],
                args[0].startsWith("jdbc:mysql:") ? "bk_sale_reader" : "sa",
                args[0].startsWith("jdbc:mysql:") ? System.getenv("BK_SALE_MYSQL_READ_PW") : "")) {
            db.setReadOnly(true);
            var pending = expected.path("restorePending");
            int singleCount = pending.isObject() ? 2 : 1;
            exact(db, singleCount, "SELECT COUNT(*) FROM marketing_case_body_right");
            exact(db, singleCount + (expected.path("sameHouseOnSale").asBoolean() ? 1 : 0),
                    "SELECT COUNT(*) FROM marketing_publication_right");
            exact(db, singleCount, "SELECT COUNT(*) FROM marketing_case_final_approval");
            // 从原稿及真实过户版本串到冻结包、正文/图片用权和终审，不把各自独立的成功拼接。
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_case_final_approval f
                    JOIN marketing_department_channel c ON c.account_id=f.account_id AND c.binding_version=f.binding_version
                    JOIN marketing_case_body_right b ON b.right_id=f.body_right_id
                    JOIN marketing_publication_right i ON i.right_id=f.image_right_id
                    JOIN marketing_trade_draft_sale_origin o ON o.draft_id=f.draft_id AND o.actor_user_id=f.owner_user_id
                    JOIN marketing_trade_draft_revision r ON r.draft_id=f.draft_id AND r.revision=f.revision
                    WHERE f.decision_id=? AND f.draft_id=? AND f.packet_id=? AND f.preview_hash=? AND f.revision=?
                      AND b.right_id=? AND i.right_id=? AND o.legacy_content_id=? AND o.legacy_revision=?
                      AND r.source_id=? AND r.listing_version='listing-v2' AND r.basis_ref=?
                      AND f.owner_user_id=103 AND f.reviewer_user_id=108 AND c.department_id=81 AND f.account_id=7
                      AND b.reviewer_user_id=108 AND i.approved_by=108
                      AND b.draft_id=f.draft_id AND i.content_id=f.draft_id
                      AND b.revision=f.revision AND i.content_revision=f.revision
                      AND b.body_hash=f.body_hash AND i.content_hash=f.frozen_hash AND f.basis_ref=r.basis_ref
                      AND b.account_id=f.account_id AND i.account_id=f.account_id
                      AND b.binding_version=f.binding_version AND i.binding_version=f.binding_version
                    """, expected.path("decision").asText(), expected.path("draftId").asText(),
                    expected.path("packetId").asText(), expected.path("previewSha256").asText(),
                    expected.path("revision").asLong(), expected.path("body").asText(), expected.path("image").asText(),
                    expected.path("origin").asText(), expected.path("originRevision").asLong(1),
                    expected.path("listingId").asText(), expected.path("caseBasis").asText());
            var rejected = expected.path("rejected");
            if (rejected.isArray() && !rejected.isEmpty()) {
                verifyRejected(db, expected, rejected, expected.path("unchanged"));
                System.out.println("PACKAGED_CASE_MANUAL_FINDINGS_LEDGER_OK");
            }
            var groupQueue = expected.path("groupQueue");
            var replacement = expected.path("groupReplacement");
            var independent = expected.path("groupLossSecond");
            int extra = (replacement.isObject() ? 1 : 0) + (independent.isObject() ? 1 : 0);
            var second = expected.path("secondImage");
            if (second.isObject()) {
                String draft = expected.path("draftId").asText();
                long revision = expected.path("revision").asLong();
                exact(db, 2, "SELECT COUNT(*) FROM marketing_trade_image_candidate WHERE draft_id=? AND revision=?", draft, revision);
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_candidate
                        WHERE candidate_id=? AND draft_id=? AND revision=? AND actor_user_id=103 AND image_uuid=? AND image_revision=?
                        """, second.path("candidateId").asText(), draft, revision, second.path("assetId").asText(),
                        second.path("imageVersion").asLong());
                // 仍只有选中的确切单图进入审核；审前组中的第二张没有用权或投递。
                exact(db, 1, "SELECT COUNT(*) FROM marketing_trade_image_review_packet WHERE draft_id=? AND revision=?", draft, revision);
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_review_packet
                        WHERE packet_id=? AND candidate_id=? AND draft_id=? AND revision=? AND preview_hash=?
                        """, expected.path("packetId").asText(), second.path("chosenCandidateId").asText(), draft, revision,
                        HexFormat.of().parseHex(expected.path("previewSha256").asText()));
                exact(db, 0, "SELECT COUNT(*) FROM marketing_publication_right WHERE image_uuid=?", second.path("assetId").asText());
                exact(db, 0, """
                        SELECT COUNT(*) FROM marketing_publication_delivery_use u
                        JOIN marketing_publication_delivery_attempt a ON a.attempt_id=u.attempt_id
                        WHERE u.image_uuid=? AND a.content_id=?
                        """, second.path("assetId").asText(), draft);
                System.out.println("PACKAGED_CASE_DOUBLE_IMAGE_NEGATIVE_LEDGER_OK");
            }
            var returnedGroup = expected.path("groupFinding");
            var submission = expected.path("groupSubmission");
            var group = expected.path("groupEvidence");
            if (group.isObject()) {
                var items = group.path("images");
                exact(db, (returnedGroup.isObject() ? 3 : submission.isObject() ? 2 : 1) + extra,
                        "SELECT COUNT(*) FROM marketing_trade_image_group_evidence");
                // 独立的冷读只使用原组选图和原字节，单图发布回执不参与证明双图组。
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_evidence g
                        WHERE g.actor_user_id=103 AND g.group_id=? AND g.draft_id=? AND g.revision=?
                          AND g.group_hash=? AND g.candidate_a_id=? AND g.candidate_b_id=?
                          AND g.preview_a_hash=? AND g.preview_b_hash=?
                          AND SHA2(g.preview_a_png,256)=LOWER(HEX(g.preview_a_hash))
                          AND SHA2(g.preview_b_png,256)=LOWER(HEX(g.preview_b_hash))
                        """, group.path("groupId").asText(), group.path("draftId").asText(),
                        group.path("revision").asLong(), HexFormat.of().parseHex(group.path("groupHash").asText()),
                        items.get(0).path("candidateId").asText(), items.get(1).path("candidateId").asText(),
                        HexFormat.of().parseHex(items.get(0).path("previewSha256").asText()),
                        HexFormat.of().parseHex(items.get(1).path("previewSha256").asText()));
                System.out.println("PACKAGED_CASE_GROUP_FROZEN_NATIVE_LEDGER_OK");
            }
            if (submission.isObject()) {
                exact(db, (returnedGroup.isObject() ? 2 : 1) + extra, "SELECT COUNT(*) FROM marketing_trade_image_group_submission");
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_submission s
                        JOIN marketing_trade_image_group_evidence g ON g.group_id=s.group_id
                          AND g.group_hash=s.group_hash AND g.draft_id=s.draft_id AND g.revision=s.revision
                        JOIN marketing_trade_draft_revision r ON r.draft_id=s.draft_id AND r.revision=s.revision
                        WHERE s.actor_user_id=103 AND g.actor_user_id=103 AND s.submission_id=? AND s.group_id=?
                          AND s.draft_id=? AND s.revision=? AND s.group_hash=? AND s.basis_ref=? AND s.listing_version=?
                          AND s.basis_ref=r.basis_ref AND s.listing_version=r.listing_version
                          AND r.content_digest=s.content_digest
                          AND SHA2(g.preview_a_png,256)=LOWER(HEX(g.preview_a_hash))
                          AND SHA2(g.preview_b_png,256)=LOWER(HEX(g.preview_b_hash))
                        """, submission.path("submissionId").asText(), submission.path("groupId").asText(),
                        submission.path("draftId").asText(), submission.path("revision").asLong(),
                        HexFormat.of().parseHex(submission.path("groupHash").asText()),
                        submission.path("basisRef").asText(), submission.path("listingVersion").asText());
                noReleaseFacts(db, submission.path("draftId").asText(), submission.path("revision").asLong(), groupQueue);
                System.out.println("PACKAGED_CASE_GROUP_EXPLICIT_REVIEW_NATIVE_LEDGER_OK");
            }
            var internal = expected.path("groupConfirmation");
            if (internal.isObject()) {
                exact(db, 1 + extra, "SELECT COUNT(*) FROM marketing_trade_image_group_confirmation");
                var previews = internal.path("previewSha256");
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_confirmation c
                        JOIN marketing_trade_image_group_submission s ON s.submission_id=c.submission_id
                          AND s.group_id=c.group_id AND s.draft_id=c.draft_id AND s.revision=c.revision
                          AND s.actor_user_id=c.actor_user_id AND s.content_digest=c.content_digest AND s.group_hash=c.group_hash
                        JOIN marketing_trade_image_group_evidence g ON g.group_id=s.group_id AND g.group_hash=c.group_hash
                        WHERE c.confirmation_id=? AND c.submission_id=? AND c.group_id=? AND c.actor_user_id=103
                          AND c.preview_a_hash=? AND c.preview_b_hash=?
                          AND g.preview_a_hash=c.preview_a_hash AND g.preview_b_hash=c.preview_b_hash
                          AND SHA2(g.preview_a_png,256)=LOWER(HEX(c.preview_a_hash))
                          AND SHA2(g.preview_b_png,256)=LOWER(HEX(c.preview_b_hash))
                        """, internal.path("confirmationId").asText(), internal.path("submissionId").asText(),
                        internal.path("groupId").asText(), HexFormat.of().parseHex(previews.get(0).asText()),
                        HexFormat.of().parseHex(previews.get(1).asText()));
                noReleaseFacts(db, internal.path("draftId").asText(), internal.path("revision").asLong(), groupQueue);
                System.out.println("PACKAGED_CASE_GROUP_MANUAL_INTERNAL_NATIVE_LEDGER_OK");
            }
            var previewHandoffs = expected.path("groupPreviewHandoffs");
            if (previewHandoffs.isObject()) {
                exact(db, 2 + extra, "SELECT COUNT(*) FROM marketing_trade_image_group_preview_handoff");
                for (var state : java.util.List.of("revoked", "active")) {
                    // 重启回读交接关系及原组摘要，不重新开放历史稿的阅览。
                    exact(db, 1, """
                            SELECT COUNT(*) FROM marketing_trade_image_group_preview_handoff h
                            JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=h.confirmation_id
                              AND c.actor_user_id=h.owner_user_id AND c.group_hash=h.group_hash
                            WHERE h.handoff_id=? AND h.account_id=7 AND h.binding_version=1
                              AND h.owner_user_id=103 AND h.reviewer_user_id=108 AND h.confirmation_id=?
                              AND h.expires_ms-h.created_ms=1800000
                              AND ((?='revoked' AND h.revoked_ms IS NOT NULL)
                                 OR (?='active' AND h.revoked_ms IS NULL))
                            """, previewHandoffs.path(state).asText(), internal.path("confirmationId").asText(), state, state);
                }
                System.out.println("PACKAGED_CASE_GROUP_PREVIEW_HANDOFF_NATIVE_LEDGER_OK");
            }
            var groupFinal = expected.path("groupFinalApproval");
            var groupSource = expected.path("groupSourceProof");
            if (groupSource.isObject()) {
                exact(db, (groupFinal.isObject() ? 2 : 1) + extra, "SELECT COUNT(*) FROM marketing_trade_image_group_source_proof");
                // 重启后独立重算站内绑定；历史回执不是新的 Listing 核验，也没有终审事实。
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_source_proof p
                        JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=p.confirmation_id
                        JOIN marketing_trade_draft_revision r ON r.draft_id=c.draft_id AND r.revision=c.revision
                        WHERE p.proof_id=? AND p.actor_user_id=c.actor_user_id AND c.actor_user_id=103 AND c.confirmation_id=?
                          AND c.group_id=? AND p.checked_ms>0 AND p.expires_ms-p.checked_ms BETWEEN 1 AND 30000
                          AND HEX(p.evidence_hash)=UPPER(SHA2(CONCAT_WS(CHAR(10),'trade-case:group-source:v1',
                              p.actor_user_id,c.draft_id,c.revision,c.group_id,LOWER(HEX(c.group_hash)),c.submission_id,
                              c.confirmation_id,LOWER(HEX(c.content_digest)),r.source_id,r.listing_version,r.basis_ref),256))
                        """, groupSource.path("proofId").asText(), groupSource.path("confirmationId").asText(),
                        groupSource.path("groupId").asText());
                System.out.println("PACKAGED_CASE_GROUP_LISTING_SOURCE_PROOF_NATIVE_LEDGER_OK");
            }
            var groupRights = expected.path("groupRights");
            var queueLoss = expected.path("groupQueueLoss");
            if (groupRights.isArray()) {
                exact(db, 3 + 3 * extra + (queueLoss.isObject() ? 1 : 0), "SELECT COUNT(*) FROM marketing_trade_image_group_right");
                for (int position = 0; position < 3; position++) {
                    var part = groupRights.get(position);
                    int revoked = position == 1 || position == 2 && independent.isObject() ? 1 : 0;
                    // 独立回读把已撤回的首图保留为历史；不与旧单图授权台账混计。
                    exact(db, 1, """
                            SELECT COUNT(*) FROM marketing_trade_image_group_right
                            WHERE right_id=? AND account_id=7 AND binding_version=1 AND confirmation_id=?
                              AND part_position=? AND purpose='TRADE_COMPLETED_CASE' AND part_hash=?
                              AND reviewer_user_id=108 AND evidence_ref=? AND expires_epoch=?
                              AND ((?=1 AND revoked_epoch IS NOT NULL AND revoked_by=108)
                                 OR (?<>1 AND revoked_epoch IS NULL AND revoked_by IS NULL))
                            """, part.path("rightId").asText(), internal.path("confirmationId").asText(), position,
                            part.path("partHash").asText(), part.path("evidenceRef").asText(), part.path("expires").asLong(),
                            revoked, revoked);
                }
                System.out.println("PACKAGED_CASE_GROUP_RIGHTS_SIGNED_NATIVE_LEDGER_OK");
            }
            if (groupFinal.isObject()) {
                exact(db, 1 + extra, "SELECT COUNT(*) FROM marketing_trade_image_group_final_approval");
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_final_approval a
                        JOIN marketing_trade_image_group_preview_handoff h ON h.handoff_id=a.handoff_id
                           AND h.account_id=a.account_id AND h.binding_version=a.binding_version
                           AND h.confirmation_id=a.confirmation_id AND h.owner_user_id=a.owner_user_id
                           AND h.reviewer_user_id=a.reviewer_user_id
                        JOIN marketing_trade_image_group_source_proof s ON s.proof_id=a.source_proof_id
                           AND s.confirmation_id=a.confirmation_id AND s.actor_user_id=a.owner_user_id
                        WHERE a.decision_id=? AND a.handoff_id=? AND a.source_proof_id=? AND a.confirmation_id=?
                           AND a.account_id=7 AND a.binding_version=1 AND a.owner_user_id=103 AND a.reviewer_user_id=108
                           AND a.body_right_id=? AND a.first_image_right_id=? AND a.second_image_right_id=?
                           AND a.approved_ms>=s.checked_ms AND a.approved_ms<s.expires_ms
                        """, groupFinal.path("decisionId").asText(), groupFinal.path("handoffId").asText(),
                        groupFinal.path("sourceProofId").asText(), internal.path("confirmationId").asText(),
                        groupRights.get(0).path("rightId").asText(), groupRights.get(1).path("rightId").asText(),
                        groupRights.get(2).path("rightId").asText());
                noReleaseFacts(db, internal.path("draftId").asText(), internal.path("revision").asLong(), groupQueue);
                if (groupQueue.isObject() && groupFinal.path("decisionId").equals(groupQueue.path("approvalId"))) {
                    verifyGroupQueue(db, groupQueue, groupRights);
                    System.out.println("PACKAGED_CASE_GROUP_ENQUEUE_NATIVE_LEDGER_OK");
                }
                System.out.println("PACKAGED_CASE_GROUP_FINAL_APPROVAL_NATIVE_LEDGER_OK");
            }
            if (returnedGroup.isObject()) {
                exact(db, 2 + extra, "SELECT COUNT(*) FROM marketing_trade_image_group_decision");
                var previews = returnedGroup.path("previewSha256");
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_decision f
                        JOIN marketing_trade_image_group_submission s ON s.submission_id=f.submission_id
                          AND s.actor_user_id=f.actor_user_id
                        JOIN marketing_trade_image_group_evidence g ON g.group_id=s.group_id AND g.group_hash=s.group_hash
                          AND g.actor_user_id=s.actor_user_id AND g.draft_id=s.draft_id AND g.revision=s.revision
                        WHERE f.decision_kind='RETURN' AND f.decision_id=? AND f.submission_id=? AND f.reason_code=?
                          AND f.actor_user_id=103 AND g.group_id=? AND g.preview_a_hash=? AND g.preview_b_hash=?
                          AND SHA2(g.preview_a_png,256)=LOWER(HEX(g.preview_a_hash))
                          AND SHA2(g.preview_b_png,256)=LOWER(HEX(g.preview_b_hash))
                        """, returnedGroup.path("findingId").asText(), returnedGroup.path("submissionId").asText(),
                        returnedGroup.path("reason").asText(), returnedGroup.path("groupId").asText(),
                        HexFormat.of().parseHex(previews.get(0).asText()), HexFormat.of().parseHex(previews.get(1).asText()));
                exact(db, 0, "SELECT COUNT(*) FROM marketing_trade_image_group_confirmation WHERE submission_id=?",
                        returnedGroup.path("submissionId").asText());
                int old = returnedGroup.path("revision").asInt();
                noReleaseFacts(db, returnedGroup.path("draftId").asText(), old);
                noReleaseFacts(db, returnedGroup.path("draftId").asText(), old + 1, groupQueue);
                System.out.println("PACKAGED_CASE_GROUP_MANUAL_RETURN_NATIVE_LEDGER_OK");
            }
            if (replacement.isObject()) {
                verifyReplacement(db, replacement, internal, groupFinal, groupQueue);
                System.out.println("PACKAGED_CASE_GROUP_REPLACEMENT_NATIVE_LEDGER_OK");
            }
            if (queueLoss.isObject()) {
                var row = queueLoss.path("image");
                String attempt = groupQueue.path("ack").path("queueMessageKey").asText();
                // 查询未写处置或通知，独立准备过的替代许可也没有覆盖历史消息引用。
                exact(db, 0, "SELECT COUNT(*) FROM marketing_publication_right_loss WHERE attempt_id=?", attempt);
                exact(db, 0, "SELECT COUNT(*) FROM marketing_publication_loss_notice");
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_publication_delivery_use u
                        JOIN marketing_trade_image_group_right original ON original.right_id=u.right_id
                        JOIN marketing_trade_image_group_right newer ON newer.account_id=original.account_id
                          AND newer.binding_version=original.binding_version AND newer.confirmation_id=original.confirmation_id
                          AND newer.part_position=original.part_position AND newer.purpose=original.purpose
                          AND newer.part_hash=original.part_hash AND newer.right_id<>original.right_id
                        WHERE u.attempt_id=? AND u.image_uuid=? AND u.image_version=? AND original.right_id=?
                          AND original.part_position=1 AND original.revoked_epoch=? AND newer.right_id=? AND newer.revoked_epoch IS NULL
                        """, attempt, row.path("imageUuid").asText(), row.path("imageVersion").asLong(),
                        row.path("originalRightId").asText(), java.time.Instant.parse(row.path("originalRightEndedAt").asText()).getEpochSecond(),
                        queueLoss.path("alternativeId").asText());
                System.out.println("PACKAGED_CASE_GROUP_QUEUE_LOSS_NATIVE_LEDGER_OK");
            }
            if (independent.isObject()) {
                var secondQueue = independent.path("queue");
                var secondRights = independent.path("rights");
                verifyGroupQueue(db, secondQueue, secondRights);
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_right
                        WHERE right_id=? AND confirmation_id=? AND part_position=2 AND revoked_by=108 AND revoked_epoch IS NOT NULL
                        """, secondRights.get(2).path("rightId").asText(),
                        secondQueue.path("groupRef").path("confirmationId").asText());
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_image_group_right
                        WHERE right_id=? AND part_position=2 AND revoked_by=108 AND revoked_epoch=?
                        """, queueLoss.path("secondOriginalImage").path("originalRightId").asText(),
                        java.time.Instant.parse(queueLoss.path("secondOriginalImage").path("originalRightEndedAt").asText()).getEpochSecond());
                exact(db, 0, "SELECT COUNT(*) FROM marketing_publication_right_loss");
                System.out.println("PACKAGED_CASE_GROUP_QUEUE_LOSS_TWO_DRAFTS_NATIVE_OK");
            }
            var queue = expected.path("queueReceipt");
            var restoredQueue = pending.path("queueReceipt");
            exact(db, (queue.isObject() ? 1 : 0) + (groupQueue.isObject() ? 1 : 0) + (independent.isObject() ? 1 : 0)
                            + (restoredQueue.isObject() ? 1 : 0) + (expected.path("sameHouseOnSale").asBoolean() ? 1 : 0),
                    "SELECT COUNT(*) FROM marketing_publication_delivery_attempt");
            if (queue.isObject()) verifySingleQueue(db, expected);
            if (pending.isObject()) {
                // 同一房源的另一份稿有自己确切的正文用权、图片用权和终审。
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_case_final_approval f
                        JOIN marketing_case_body_right b ON b.right_id=f.body_right_id
                        JOIN marketing_publication_right i ON i.right_id=f.image_right_id
                        JOIN marketing_trade_draft_revision r ON r.draft_id=f.draft_id AND r.revision=f.revision
                        WHERE f.decision_id=? AND f.draft_id=? AND f.packet_id=? AND f.preview_hash=? AND f.revision=?
                          AND b.right_id=? AND i.right_id=? AND b.draft_id=f.draft_id AND i.content_id=f.draft_id
                          AND b.revision=f.revision AND i.content_revision=f.revision AND i.content_hash=f.frozen_hash
                          AND r.source_id=? AND r.basis_ref=? AND r.basis_ref=f.basis_ref
                          AND f.owner_user_id=103 AND f.reviewer_user_id=108 AND f.account_id=7 AND f.binding_version=1
                        """, pending.path("decision").asText(), pending.path("draftId").asText(), pending.path("packetId").asText(),
                        pending.path("previewSha256").asText(), pending.path("revision").asLong(), pending.path("body").asText(),
                        pending.path("image").asText(), expected.path("listingId").asText(), expected.path("caseBasis").asText());
                exact(db, restoredQueue.isObject() ? 1 : 0,
                        "SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE content_id=?", pending.path("draftId").asText());
                if (restoredQueue.isObject()) {
                    verifySingleQueue(db, pending);
                    System.out.println("PACKAGED_ROLLBACK_MQ_TWO_EXACT_LEDGER_RECEIPTS_OK");
                }
            }
            if (args.length == 3) {
                var restored = new ObjectMapper().readTree(Path.of(args[2]).toFile());
                verifyRestoredDraft(db, expected, restored);
                System.out.println("PACKAGED_ROLLBACK_FIRST_PRIVATE_DRAFT_LEDGER_OK");
            }
            if (independent.isObject()) printGroupQueueSnapshot(db);
            if (expected.path("privateImports").isObject()) verifyPrivateImports(db, expected.path("privateImports"));
        }
        System.out.println("PACKAGED_CONVERTED_CASE_RIGHTS_LEDGER_OK");
    }

    private static void verifySingleQueue(Connection db, JsonNode expected) throws Exception {
        var receipt = expected.path("queueReceipt");
        exact(db, 1, """
                SELECT COUNT(*) FROM marketing_publication_delivery_attempt a
                JOIN marketing_case_final_approval f ON f.decision_id=a.plan_id
                WHERE a.attempt_id=? AND a.receipt_id=? AND a.status='ENQUEUED'
                  AND a.platform='PUBLICATION_MQ' AND a.external_id IS NULL
                  AND a.content_id=f.draft_id AND a.content_revision=f.revision AND f.decision_id=?
                """, receipt.path("queueMessageKey").asText(), receipt.path("receiptId").asText(),
                expected.path("decision").asText());
    }

    private static void verifyRestoredDraft(Connection db, JsonNode original, JsonNode restored) throws Exception {
        String id = restored.path("draftId").asText();
        if (id.isBlank() || id.equals(original.path("draftId").asText()) || !original.path("queueReceipt").isObject()) {
            throw new AssertionError("回切必须保存另一份稿，并保留原入队回执");
        }
        // 原请求跨账号重放不能多写；恰好三份稿：原直接私稿、原已入队转换稿、本轮新私稿。
        exact(db, 3, "SELECT COUNT(*) FROM marketing_trade_draft");
        exact(db, 1, "SELECT COUNT(*) FROM marketing_trade_draft_revision WHERE draft_id=?", id);
        exact(db, 1, "SELECT COUNT(*) FROM marketing_trade_draft_revision WHERE request_id=?", restored.path("requestId").asText());
        exact(db, 1, """
                SELECT COUNT(*) FROM marketing_trade_draft d
                JOIN marketing_trade_draft_revision r ON r.draft_id=d.draft_id AND r.revision=d.current_revision
                WHERE d.draft_id=? AND d.current_revision=1 AND d.actor_user_id=103 AND r.actor_user_id=103
                  AND r.request_id=? AND r.source_id=? AND r.marketing_use='COMPLETED_CASE'
                  AND r.listing_version='listing-v2' AND r.basis_ref=? AND LOWER(HEX(r.content_digest))=?
                """, id, restored.path("requestId").asText(), original.path("listingId").asText(),
                original.path("caseBasis").asText(), restored.path("contentDigest").asText());
        exact(db, 0, "SELECT COUNT(*) FROM marketing_trade_draft_review WHERE draft_id=?", id);
        noReleaseFacts(db, id, 1);
    }

    private static void verifyPrivateImports(Connection db, JsonNode imports) throws Exception {
        exact(db, 2, "SELECT COUNT(*) FROM marketing_private_image_import");
        for (var image : imports.path("images")) {
            String id = image.path("imageUuid").asText();
            // 私有来源与可投递引用必须仍分离，确认数据库没有继承原图的任何关系。
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_private_image_import
                    WHERE image_uuid=? AND owner_user_id=? AND owner_slot=1 AND request_id='private-offsite-reimport'
                      AND request_hash=? AND content_hash=? AND SHA2(png_bytes,256)=content_hash AND OCTET_LENGTH(png_bytes)=?
                    """, id, image.path("owner").asLong(), imports.path("requestHash").asText(),
                    imports.path("contentHash").asText(), imports.path("storedLength").asInt());
            for (String table : java.util.List.of("marketing_draft_image_success", "marketing_draft_image_publication",
                    "marketing_root_derivative_draft", "marketing_trade_image_candidate",
                    "marketing_publication_right", "marketing_publication_delivery_use")) {
                exact(db, 0, "SELECT COUNT(*) FROM " + table + " WHERE image_uuid=?", id);
            }
        }
        exact(db, 1, "SELECT COUNT(*) FROM marketing_draft_image_success WHERE image_uuid=? AND image_hash=?",
                imports.path("original").asText(), imports.path("contentHash").asText());
        System.out.println("PACKAGED_PRIVATE_IMAGE_IMPORT_NATIVE_LEDGER_OK");
    }

    private static void printGroupQueueSnapshot(Connection db) throws Exception {
        // 同一库对每条原回执、逐图引用和实效许可取有序摘要；不同范围的数据不能抵消一条记录的变动。
        var mapper = new ObjectMapper();
        var tableRows = mapper.createArrayNode();
        for (String query : java.util.List.of(
                "SELECT * FROM marketing_publication_delivery_attempt ORDER BY attempt_id",
                "SELECT * FROM marketing_publication_delivery_use ORDER BY attempt_id,image_uuid",
                "SELECT * FROM marketing_trade_image_group_right ORDER BY right_id",
                """
                SELECT decision_id,account_id,binding_version,owner_user_id,reviewer_user_id,confirmation_id,handoff_id,
                    source_proof_id,request_id,HEX(evidence_hash),body_right_id,first_image_right_id,second_image_right_id,approved_ms
                FROM marketing_trade_image_group_final_approval ORDER BY decision_id
                """)) {
            var table = tableRows.addArray();
            try (var statement = db.createStatement(); var rows = statement.executeQuery(query)) {
                int size = rows.getMetaData().getColumnCount();
                while (rows.next()) {
                    var row = table.addArray();
                    for (int col = 1; col <= size; col++) row.add(rows.getString(col));
                }
            }
        }
        String hash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsBytes(tableRows)));
        System.out.println("PACKAGED_CASE_GROUP_QUEUE_DB_SNAPSHOT " + hash);
    }

    private static void verifyRejected(Connection db, JsonNode expected, JsonNode rejected, JsonNode unchanged) throws Exception {
        if (rejected.size() != 3 || expected.path("revision").asLong() != 5 || unchanged.path("revision").asLong() != 4) {
            throw new AssertionError("预期三次退回、原图原文重送被拦和第五版唯一批准");
        }
        exact(db, 3, "SELECT COUNT(*) FROM marketing_trade_image_finding");
        exact(db, 3, "SELECT COUNT(*) FROM marketing_trade_draft_correction");
        String draft = expected.path("draftId").asText();
        for (var packet : rejected) {
            long revision = packet.path("revision").asLong();
            // 三条发现须落在原冻结字节与同一稿，不能用其他版本的退回补齐证据。
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_trade_image_finding f
                    JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id
                    JOIN marketing_trade_image_candidate img ON img.candidate_id=p.candidate_id
                    JOIN marketing_trade_draft_correction c ON c.source_packet_id=p.packet_id AND c.source_finding_id=f.finding_id
                    WHERE p.draft_id=? AND p.revision=? AND p.packet_id=? AND p.preview_hash=? AND img.image_uuid=?
                      AND f.finding_id=? AND f.reason_code=? AND f.actor_user_id=103
                      AND c.draft_id=p.draft_id AND c.source_revision=p.revision AND c.revision=p.revision+1
                    """, draft, revision, packet.path("packetId").asText(),
                    HexFormat.of().parseHex(packet.path("previewSha256").asText()), packet.path("imageUuid").asText(),
                    packet.path("findingId").asText(), packet.path("reason").asText());
            noReleaseFacts(db, draft, revision);
        }
        exact(db, 1, """
                SELECT COUNT(*) FROM marketing_trade_image_internal_confirmation cf
                JOIN marketing_trade_image_review_packet p ON p.packet_id=cf.packet_id AND p.preview_hash=cf.preview_hash
                WHERE p.draft_id=? AND p.packet_id=? AND p.revision=? AND p.preview_hash=?
                """, draft, unchanged.path("packetId").asText(), unchanged.path("revision").asLong(),
                HexFormat.of().parseHex(unchanged.path("previewSha256").asText()));
        noReleaseFacts(db, draft, unchanged.path("revision").asLong());
    }

    private static void verifyReplacement(Connection db, JsonNode next, JsonNode old, JsonNode oldFinal,
                                          JsonNode queue) throws Exception {
        var target = next.path("target");
        var rights = next.path("rights");
        var images = next.path("images");
        String draft = target.path("draftId").asText();
        long revision = target.path("revision").asLong();
        boolean firstSendIsNew = "1".equals(next.path("mode").asText());
        if (!draft.equals(old.path("draftId").asText()) || revision <= old.path("revision").asLong()
                || target.path("groupHash").equals(old.path("groupHash"))
                || !queue.path("approvalId").equals(firstSendIsNew ? next.path("final") : oldFinal.path("decisionId"))) {
            throw new AssertionError("换图后必须保留同逻辑稿和首发对应的唯一旧或新终审");
        }
        // 原、新终审分别保留；新版只以原顺序的已冻结字节、对应新许可和本次过户核验为证据。
        exact(db, 1, """
                SELECT COUNT(*) FROM marketing_trade_image_group_final_approval a
                JOIN marketing_trade_image_group_preview_handoff h ON h.handoff_id=a.handoff_id
                  AND h.confirmation_id=a.confirmation_id AND h.owner_user_id=a.owner_user_id
                  AND h.reviewer_user_id=a.reviewer_user_id
                JOIN marketing_trade_image_group_source_proof p ON p.proof_id=a.source_proof_id
                  AND p.actor_user_id=a.owner_user_id AND p.confirmation_id=a.confirmation_id
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=a.confirmation_id
                JOIN marketing_trade_image_group_submission s ON s.submission_id=c.submission_id AND s.group_id=c.group_id
                JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.group_hash=c.group_hash
                JOIN marketing_trade_draft_revision r ON r.draft_id=c.draft_id AND r.revision=c.revision
                WHERE a.decision_id=? AND p.proof_id=? AND h.handoff_id=? AND c.confirmation_id=? AND s.submission_id=?
                  AND a.owner_user_id=103 AND a.reviewer_user_id=108 AND a.account_id=7 AND a.binding_version=1
                  AND c.draft_id=? AND c.revision=? AND c.group_id=? AND LOWER(HEX(c.group_hash))=?
                  AND s.basis_ref=r.basis_ref AND s.listing_version=r.listing_version
                  AND a.approved_ms>=p.checked_ms AND a.approved_ms<p.expires_ms
                  AND g.candidate_a_id=? AND g.candidate_b_id=?
                  AND SHA2(g.preview_a_png,256)=? AND SHA2(g.preview_b_png,256)=?
                  AND a.body_right_id=? AND a.first_image_right_id=? AND a.second_image_right_id=?
                """, next.path("final").asText(), next.path("sourceProof").asText(), next.path("handoff").asText(),
                target.path("confirmationId").asText(), target.path("submissionId").asText(),
                draft, revision, target.path("groupId").asText(), target.path("groupHash").asText(),
                images.get(0).path("candidateId").asText(), images.get(1).path("candidateId").asText(),
                images.get(0).path("previewSha256").asText(), images.get(1).path("previewSha256").asText(),
                rights.get(0).path("rightId").asText(), rights.get(1).path("rightId").asText(), rights.get(2).path("rightId").asText());
        for (int i = 0; i < 3; i++) {
            var part = rights.get(i);
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_trade_image_group_right
                    WHERE right_id=? AND account_id=7 AND binding_version=1 AND confirmation_id=?
                      AND part_position=? AND purpose='TRADE_COMPLETED_CASE' AND part_hash=?
                      AND reviewer_user_id=108 AND evidence_ref=? AND expires_epoch=? AND revoked_epoch IS NULL
                    """, part.path("rightId").asText(), target.path("confirmationId").asText(), i,
                    part.path("partHash").asText(), part.path("evidenceRef").asText(), part.path("expires").asLong());
        }
        exact(db, 1, "SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE account_id=7 AND content_id=?", draft);
        if (firstSendIsNew) verifyGroupQueue(db, queue, rights);
    }

    private static void verifyGroupQueue(Connection db, JsonNode queue, JsonNode rights) throws Exception {
        var ack = queue.path("ack");
        var ref = queue.path("groupRef");
        String key = ack.path("queueMessageKey").asText();
        exact(db, 1, """
                SELECT COUNT(*) FROM marketing_publication_delivery_attempt d
                JOIN marketing_trade_image_group_final_approval a ON a.decision_id=d.plan_id
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=a.confirmation_id
                WHERE d.attempt_id=? AND d.receipt_id=? AND d.status='ENQUEUED' AND d.external_id IS NULL
                  AND d.platform='PUBLICATION_MQ' AND d.account_id=a.account_id AND d.binding_version=a.binding_version
                  AND d.content_id=c.draft_id AND d.content_revision=c.revision AND d.content_hash=LOWER(HEX(c.group_hash))
                  AND d.plan_id=? AND d.content_id=? AND d.content_revision=? AND d.content_hash=?
                """, key, ack.path("receiptId").asText(), queue.path("approvalId").asText(),
                ref.path("draftId").asText(), ref.path("revision").asLong(), ref.path("groupHash").asText());
        exact(db, 2, "SELECT COUNT(*) FROM marketing_publication_delivery_use WHERE attempt_id=?", key);
        for (var image : queue.path("images")) {
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_publication_delivery_use
                    WHERE attempt_id=? AND right_id=? AND image_uuid=? AND image_version=? AND image_hash=?
                    """, key, rights.get(image.path("position").asInt()).path("rightId").asText(),
                    image.path("assetId").asText(), image.path("version").asLong(), image.path("contentHash").asText());
        }
    }

    private static void noReleaseFacts(Connection db, String draft, long revision) throws Exception {
        noReleaseFacts(db, draft, revision, null);
    }

    private static void noReleaseFacts(Connection db, String draft, long revision, JsonNode groupQueue) throws Exception {
        exact(db, 0, "SELECT COUNT(*) FROM marketing_case_final_approval WHERE draft_id=? AND revision=?", draft, revision);
        exact(db, 0, "SELECT COUNT(*) FROM marketing_case_body_right WHERE draft_id=? AND revision=?", draft, revision);
        exact(db, 0, "SELECT COUNT(*) FROM marketing_publication_right WHERE content_id=? AND content_revision=?", draft, revision);
        var ref = groupQueue == null ? null : groupQueue.path("groupRef");
        int allowed = ref != null && draft.equals(ref.path("draftId").asText()) && revision == ref.path("revision").asLong() ? 1 : 0;
        exact(db, allowed, "SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE content_id=? AND content_revision=?", draft, revision);
    }

    private static void exact(Connection db, int expected, String sql, Object... values) throws Exception {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != expected) throw new AssertionError("转换稿用权台账与实际回执不一致");
            }
        }
    }
}
