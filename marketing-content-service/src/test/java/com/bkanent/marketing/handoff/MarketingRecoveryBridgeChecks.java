package com.bkanent.marketing.handoff;

import static com.bkanent.common.authz.MarketingHandoffOperations.ASSIGN;
import static com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;
import static com.bkanent.common.authz.MarketingHandoffOperations.READ_RECOVERY_SCOPE;
import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT;
import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Kind.DUTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 两个隔离模块的受权只读盘点联验；交换的签名公钥与回执均为当次样本。 */
public final class MarketingRecoveryBridgeChecks {
    private MarketingRecoveryBridgeChecks() { }

    public static AuthzRequestScope.Scope signedFixtureImageWriter(KeyPair key,long user,String operation) {
        return signed(key,8,List.of(operation),user,0,"/internal-synthetic/pending-image-choose",new byte[0],ignored->{});
    }

    public static void pendingCase(JdbcTemplate db,ObjectMapper json,Path bridge,boolean warm) throws Exception {
        var clock=Clock.systemUTC();
        var keyFile=bridge.resolve("pending-probe-key.json");
        final KeyPair marker;
        if (warm) {
            var ledger=new MarketingHandoffEvidenceLedger(db,clock);
            var now=clock.instant();
            ledger.recordCanonical(ASSIGNMENT,0,new MarketingHandoffEvidenceLedger.Subject(11,51,52,152),
                    99,"isolated-pending-assignment",now.minusSeconds(30),now.plusSeconds(600));
            ledger.recordCanonical(DUTY,0,new MarketingHandoffEvidenceLedger.Subject(11,0,52,152),
                    99,"isolated-pending-duty",now.minusSeconds(30),now.plusSeconds(600));
            marker=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            // 只在一次性隔离夹具内保存临时签名器，使两次启动可比较同案不透明标识；不输出私钥。
            write(keyFile,json.writeValueAsString(Map.of("public",ServiceIdentityCrypto.encodePublicKey(marker.getPublic()),
                    "private",Base64.getEncoder().encodeToString(marker.getPrivate().getEncoded()))));
            try (var ignored=signed(marker,8,List.of(ASSIGN,READ_RECOVERY_SCOPE,AUTHORIZE_PRIVATE_RECEIPT,AUTHORIZE_WORK_RECEIPT))) {
                var ref=new MarketingHandoffJointArchive(db,clock).capture(51).ref();
                write(bridge.resolve("pending-case-ref.json"),json.writeValueAsString(ref));
            }
        } else {
            var stored=json.readTree(keyFile.toFile());
            marker=new KeyPair(ServiceIdentityCrypto.decodePublicKey(stored.path("public").textValue()),
                    java.security.KeyFactory.getInstance("Ed25519").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(
                            Base64.getDecoder().decode(stored.path("private").textValue()))));
        }
        var ref=json.readValue(bridge.resolve("pending-case-ref.json").toFile(),MarketingHandoffJointArchive.Ref.class);
        var service=new MarketingHandoffRecoveryInventory(db,json,clock,"pending-isolated",marker.getPublic(),
                marker.getPrivate(),"unused-agent",marker.getPublic());
        var finalized=List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,READ_RECOVERY_SCOPE);
        try (var signed=signed(marker,8,finalized,98,0,"/internal-synthetic/pending-review-board",new byte[0],ignored->{})) {
            var department=service.issueDepartmentCase(51,ref);
            var board=service.inspectReadableCaseSources(51,ref,department);
            var pending=board.sources().stream().filter(row->"MARKETING_PENDING_REVIEW".equals(row.source())).findFirst().orElseThrow();
            if (warm) {
                assertThat(pending.items()).hasSize(2).noneMatch(MarketingHandoffReceiptAudit.SourceItem::received);
                assertThat(pending.missingRefs()).hasSize(2);
                System.out.println("HANDOFF_MARKETING_PENDING_REVIEW_TRUE_CASE_WARM_MISSING_ACK_OK");
            }
            assertThat(pending.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
            assertThat(pending.items()).hasSize(2);
            assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
            var pendingWire=json.readTree(bridge.resolve("pending-wait.json").toFile());
            var body=json.writeValueAsString(board);
            assertThat(body).doesNotContain(pendingWire.path("messageId").textValue(),
                    pendingWire.at("/payload/challengeId").textValue(),
                    pendingWire.at("/payload/view/draft/ref/contentId").textValue(),"fixture-session");
            var snapshot=bridge.resolve("pending-case-board.json");
            if (warm) {
                var receipt=exercisePendingReceipt(db,clock,marker,ref,pending);
                var after=service.inspectReadableCaseSources(51,ref,department);
                var afterPending=after.sources().stream().filter(row->"MARKETING_PENDING_REVIEW".equals(row.source())).findFirst().orElseThrow();
                assertThat(afterPending.items()).filteredOn(MarketingHandoffReceiptAudit.SourceItem::received)
                        .singleElement().satisfies(item->assertThat(item.opaqueRef()).isEqualTo(receipt.target().subject()));
                assertThat(afterPending.missingRefs()).hasSize(1).doesNotContain(receipt.target().subject());
                assertThat(after.sources().stream().filter(row->!row.source().equals("MARKETING_PENDING_REVIEW")).toList())
                        .isEqualTo(board.sources().stream().filter(row->!row.source().equals("MARKETING_PENDING_REVIEW")).toList());
                assertThat(after.status()).isEqualTo("INCOMPLETE_INVENTORY");
                write(snapshot,json.writeValueAsString(after));
                write(bridge.resolve("pending-original-receipt"),receipt.ref().toString());
                System.out.println("HANDOFF_MARKETING_PENDING_REVIEW_EXACT_RECEIVER_ONLY_ONE_ACK_OK");
            } else {
                assertThat(json.readTree(body)).isEqualTo(json.readTree(snapshot.toFile()));
                assertThat(db.queryForList("""
                        SELECT receipt_ref FROM marketing_handoff_work_receipt
                        WHERE item_kind='PENDING_REVIEW' AND receiver_id=52 AND receipt_ref IS NOT NULL
                        """,String.class)).containsExactly(Files.readString(bridge.resolve("pending-original-receipt")));
                System.out.println("HANDOFF_MARKETING_PENDING_REVIEW_SAME_RECEIPT_MYSQL_COLD_OK");
            }
        }
    }

    private static MarketingHandoffItemReceipt.Receipt exercisePendingReceipt(JdbcTemplate db,Clock clock,KeyPair marker,
            MarketingHandoffJointArchive.Ref ref,MarketingHandoffReceiptAudit.SourceItems pending) {
        var pair=new MarketingHandoffEvidenceLedger(db,clock).findCanonicalPair(11,51).orElseThrow();
        var item=pending.items().get(0);
        var target=new MarketingHandoffItemReceipt.Target(ref,pair.assignment().version(),pair.duty().version(),52,
                MarketingHandoffItemReceipt.Kind.PENDING_REVIEW,item.opaqueRef(),item.version());
        var ledger=new MarketingHandoffItemReceipt(db,clock);
        var expires=clock.instant().plusSeconds(240).getEpochSecond();
        var permit=UUID.randomUUID();
        var issue=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,permit,target,expires,null);
        var scopeOps=List.of(AUTHORIZE_WORK_RECEIPT,com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE);
        var path=MarketingHandoffItemReceipt.PENDING_REVIEW_PATH;
        var tokenDigest=AuthzCanonicalHash.credentialDigest("isolated-inventory-token");
        var bound=new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var scope=signed(marker,8,scopeOps,99,0,path,issue.body(),bound::set)) {
            assertThatThrownBy(()->ledger.authorize(issue,bound.get(),tokenDigest)).isInstanceOf(AuthzException.class);
        }
        try (var scope=signed(marker,8,List.of(AUTHORIZE_WORK_RECEIPT),98,0,path,issue.body(),bound::set)) {
            assertThatThrownBy(()->ledger.authorize(issue,bound.get(),tokenDigest)).isInstanceOf(AuthzException.class);
        }
        try (var scope=signed(marker,8,scopeOps,98,0,MarketingHandoffItemReceipt.WORK_PATH,issue.body(),bound::set)) {
            assertThatThrownBy(()->ledger.authorize(issue,bound.get(),tokenDigest)).isInstanceOf(AuthzException.class);
        }
        try (var scope=signed(marker,8,scopeOps,98,0,path,issue.body(),bound::set)) {
            ledger.authorize(issue,bound.get(),tokenDigest);
        }
        var accept=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.ACCEPT,permit,target,0,"pending-original-once");
        try (var wrong=signed(marker,8,List.of(ACCEPT_WORK_RECEIPT),53,153,path,accept.body(),bound::set)) {
            assertThatThrownBy(()->ledger.accept(accept,bound.get(),tokenDigest)).isInstanceOf(AuthzException.class);
        }
        MarketingHandoffItemReceipt.Receipt receipt;
        try (var owner=signed(marker,8,List.of(ACCEPT_WORK_RECEIPT),52,152,path,accept.body(),bound::set)) {
            receipt=ledger.accept(accept,bound.get(),tokenDigest);
        }
        try (var owner=signed(marker,8,List.of(ACCEPT_WORK_RECEIPT),52,152,path,accept.body(),bound::set)) {
            assertThat(ledger.accept(accept,bound.get(),tokenDigest)).isEqualTo(receipt);
        }
        var altered=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.ACCEPT,permit,target,0,"pending-wrong-key");
        try (var owner=signed(marker,8,List.of(ACCEPT_WORK_RECEIPT),52,152,path,altered.body(),bound::set)) {
            assertThatThrownBy(()->ledger.accept(altered,bound.get(),tokenDigest)).isInstanceOf(AuthzException.class);
        }
        // 历史回执保留，稿头/挑战变化时即使仍在许可期也不得再次签收。
        var drifted=db.queryForList("SELECT content_id FROM marketing_workflow_draft WHERE owner_user_id=51",String.class);
        assertThat(drifted).hasSize(2);
        assertThat(db.update("UPDATE marketing_workflow_draft SET current_revision=current_revision+100 WHERE owner_user_id=51")).isEqualTo(2);
        try {
            assertThat(MarketingPendingReviewReceiptSource.read(db,ref,pair,clock.instant()).items()).isEmpty();
            try (var owner=signed(marker,8,List.of(ACCEPT_WORK_RECEIPT),52,152,path,accept.body(),bound::set)) {
                assertThatThrownBy(()->ledger.accept(accept,bound.get(),tokenDigest)).isInstanceOf(AuthzException.class);
            }
        } finally {
            db.update("UPDATE marketing_workflow_draft SET current_revision=current_revision-100 WHERE owner_user_id=51");
        }
        return receipt;
    }

    public static void exercise(JdbcTemplate db, ObjectMapper json, Path bridge) throws Exception {
        var clock = Clock.systemUTC();
        var now = clock.instant();
        var station = new MarketingHandoffEvidenceLedger(db, clock);
        station.recordCanonical(ASSIGNMENT, 0, new MarketingHandoffEvidenceLedger.Subject(11, 41, 42, 142),
                99, "isolated-recovery-assignment", now.minusSeconds(30), now.plusSeconds(240));
        station.recordCanonical(DUTY, 0, new MarketingHandoffEvidenceLedger.Subject(11, 0, 42, 142),
                99, "isolated-recovery-duty", now.minusSeconds(30), now.plusSeconds(240));
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var marketer = generator.generateKeyPair();
        var auth = generator.generateKeyPair();
        write(bridge.resolve("marketing-recovery-key"), ServiceIdentityCrypto.encodePublicKey(marketer.getPublic()));
        var agent = ServiceIdentityCrypto.decodePublicKey(Files.readString(await(bridge.resolve("agent-recovery-key"))));
        var service = new MarketingHandoffRecoveryInventory(db, json, clock, "bridge-marketing", marketer.getPublic(),
                marketer.getPrivate(), "bridge-agent", agent);
        var closureOps = List.of(ASSIGN, READ_RECOVERY_SCOPE, AUTHORIZE_PRIVATE_RECEIPT, AUTHORIZE_WORK_RECEIPT);
        MarketingHandoffJointArchive.Ref ref;
        MarketingRecoveryInventoryProof.RequestProof request;
        MarketingRecoveryInventoryProof.ResponseProof reply;
        try (var ignored = signed(auth, 8, closureOps)) {
            ref = new MarketingHandoffJointArchive(db, clock).capture(41).ref();
            request = service.begin(41, ref);
            write(bridge.resolve("recovery-request.json"), json.writeValueAsString(request));
            reply = json.readValue(await(bridge.resolve("recovery-response.json")).toFile(),
                    MarketingRecoveryInventoryProof.ResponseProof.class);
            var result = service.inspect(41, ref, request, reply);
            assertThat(result.certifiedOriginalCommands()).containsExactly(
                    new MarketingHandoffRecoveryInventory.Pending("handoff-save-bridge", "handoff-save-original",
                            MarketingHandoffRecoveryInventory.State.SAVED_AWAITING_AGENT),
                    new MarketingHandoffRecoveryInventory.Pending("handoff-save-no-result", "handoff-save-second",
                            MarketingHandoffRecoveryInventory.State.NO_TRUSTED_SAVED_REVISION),
                    new MarketingHandoffRecoveryInventory.Pending("handoff-approve-bridge", "handoff-approve-original",
                            MarketingHandoffRecoveryInventory.State.APPROVED_AWAITING_AGENT),
                    new MarketingHandoffRecoveryInventory.Pending("handoff-keep-bridge", "handoff-keep-original",
                            MarketingHandoffRecoveryInventory.State.APPROVED_AWAITING_AGENT),
                    new MarketingHandoffRecoveryInventory.Pending("handoff-return-bridge", "handoff-return-original",
                            MarketingHandoffRecoveryInventory.State.RETURNED_AWAITING_AGENT));
            assertThat(result.sameScopeNotClassifiable()).isOne();
            assertThat(result.coverage()).isEqualTo(
                    MarketingHandoffRecoveryInventory.Coverage.ORIGINAL_SCOPE_AND_OTHER_SOURCES_NOT_PROVEN_COMPLETE);
            var closure = service.inspectClosure(41, ref, request, reply);
            assertThat(closure.localReceipts().closureBlocker())
                    .isEqualTo(MarketingHandoffIntegrity.Review.INCOMPLETE_INVENTORY);
            assertThat(closure.agentRecovery()).isEqualTo(result);
            var exactSave = json.readValue(Files.readString(bridge.resolve("marketing-proof.json")),
                    com.bkanent.common.a2a.workflow.MarketingSaveLineage.MarketingSave.class);
            var savedOutcome = exactSave.outcome();
            var commands = result.certifiedOriginalCommands();
            assertThat(closure.linkedWorkflowDrafts()).containsExactly(
                    new MarketingHandoffRecoveryInventory.LinkedWorkflowDraft(
                            new MarketingHandoffRecoveryInventory.DraftVersion(savedOutcome.content(),
                                    savedOutcome.revision(), savedOutcome.hash()),
                            List.of(new MarketingHandoffRecoveryInventory.LinkedCommand(commands.get(0),
                                    MarketingHandoffRecoveryInventory.Kind.SAVE, null, savedOutcome.receipt()))),
                    decisionLink(bridge, json, "approve", 5, 7, commands.get(2), MarketingHandoffRecoveryInventory.Kind.APPROVE),
                    decisionLink(bridge, json, "keep", 8, 10, commands.get(3), MarketingHandoffRecoveryInventory.Kind.KEEP_DRAFT_PRICE),
                    decisionLink(bridge, json, "return", 5, 5, commands.get(4), MarketingHandoffRecoveryInventory.Kind.RETURN));
            assertThat(closure.unlinkedCommands()).containsExactly(commands.get(1));

            // 原决定真实但归档现稿的原组织不符，仍是待核，不借另一个组织的保存依据。
            var returned = closure.linkedWorkflowDrafts().get(3).draft();
            var moveSaveScope = "UPDATE marketing_workflow_draft_save_lineage SET department_id=? WHERE content_id=?";
            assertThat(db.update(moveSaveScope, 9, returned.contentId())).isOne();
            try {
                assertThat(assertThrows(AuthzException.class, () -> service.inspectClosure(41, ref, request, reply)).code())
                        .isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
            } finally {
                db.update(moveSaveScope, 8, returned.contentId());
            }

            // 稿版不变也不能用近似回执：受管请求摘要一改，就不能再关联原退回。
            var returnedTask = json.readTree(bridge.resolve("return-in-5").toFile());
            var task = returnedTask.at("/payload/agentTaskId").textValue();
            var decision = returnedTask.path("messageId").textValue();
            var readHash = "SELECT request_hash FROM marketing_workflow_draft_receipt WHERE task_id=? AND request_message_id=?";
            var setHash = "UPDATE marketing_workflow_draft_receipt SET request_hash=? WHERE task_id=? AND request_message_id=?";
            var hash = db.queryForObject(readHash, String.class, task, decision);
            assertThat(db.update(setHash, "0".repeat(64), task, decision)).isOne();
            try {
                var withoutReceipt = service.inspectClosure(41, ref, request, reply);
                assertThat(withoutReceipt.linkedWorkflowDrafts()).containsExactlyElementsOf(
                        closure.linkedWorkflowDrafts().subList(0, 3));
                assertThat(withoutReceipt.unlinkedCommands()).containsExactly(commands.get(1),
                        new MarketingHandoffRecoveryInventory.Pending("handoff-return-bridge", "handoff-return-original",
                                MarketingHandoffRecoveryInventory.State.NO_TRUSTED_RETURN_RECEIPT));
            } finally {
                db.update(setHash, hash, task, decision);
            }
            assertThat(new MarketingHandoffJointArchive(db, clock).read(41, ref).payload().workflowSaves()).contains(exactSave);
            // 稿头一变，旧命令的原回执仍是历史，但不能据此继承这份归档。
            assertThat(db.update("UPDATE marketing_workflow_draft SET current_revision=? WHERE content_id=?",
                    savedOutcome.revision() + 1, savedOutcome.content())).isOne();
            try {
                assertThat(assertThrows(AuthzException.class, () -> service.inspectClosure(41, ref, request, reply)).code())
                        .isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
            } finally {
                db.update("UPDATE marketing_workflow_draft SET current_revision=? WHERE content_id=?",
                        savedOutcome.revision(), savedOutcome.content());
            }
            assertThat(closure.gaps()).containsExactlyInAnyOrder(MarketingHandoffRecoveryInventory.ClosureGap.values());
        }
        var finalizeOps=List.of(com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,READ_RECOVERY_SCOPE);
        try (var reviewer=signed(auth,8,finalizeOps,98,0,"/internal-synthetic/recovery-board",new byte[0],ignored->{})) {
            var department=service.issueDepartmentCase(41,ref);
            var board=service.inspectAgentCaseSource(41,ref,department,boardRequest->{
                try {
                    write(bridge.resolve("recovery-board-request.json"),json.writeValueAsString(boardRequest));
                    return json.readValue(await(bridge.resolve("recovery-board-response.json")).toFile(),
                            MarketingRecoveryInventoryProof.ResponseProof.class);
                } catch (Exception failed) { throw new IllegalStateException(failed); }
            });
            var marketing=board.sources().stream().filter(row->row.source().equals("MARKETING_WORKFLOW_DRAFTS")).findFirst().orElseThrow();
            var agentRows=board.sources().stream().filter(row->row.source().equals("AGENT_RECOVERY")).findFirst().orElseThrow();
            assertThat(marketing.items()).hasSize(2);
            assertThat(marketing.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
            assertThat(marketing.items()).noneMatch(MarketingHandoffReceiptAudit.SourceItem::received);
            assertThat(marketing.missingRefs()).hasSize(2);
            // 同案只有真正同版的 SAVE 并入可接原稿。无营销正本的 SAVE 和三种不同决定仍单列。
            assertThat(agentRows.items()).hasSize(4).noneMatch(MarketingHandoffReceiptAudit.SourceItem::received);
            assertThat(agentRows.missingRefs()).hasSize(4);
            assertThat(agentRows.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
            assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
            assertThat(json.writeValueAsString(board)).doesNotContain("handoff-save-bridge","handoff-save-original",
                    "handoff-save-second","handoff-approve-bridge","handoff-return-original");
            assertThatThrownBy(()->service.inspectAgentCaseSource(41,ref,department,other->reply)).isInstanceOf(AuthzException.class);
            System.out.println("HANDOFF_AGENT_CASE_BOARD_DEDUP_EXACT_SAVE_ONLY_AND_UNKNOWN_OK");
        }
        // 无回包是独立 HTTP 请求场景，重新签名，避免一长串反例耗光首个凭据窗口而掩盖断言。
        try (var ignored = signed(auth, 8, closureOps)) {
            var missingResponse = service.begin(41, ref);
            assertThat(assertThrows(AuthzException.class, () -> service.inspectClosure(41, ref, missingResponse, null)).code())
                    .isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            assertThat(assertThrows(AuthzException.class, () -> service.inspect(41, ref, missingResponse, null)).code())
                    .isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        try (var ignored = signed(auth, 8, closureOps)) {
            assertThatThrownBy(() -> service.inspectClosure(41, ref, service.begin(41, ref), reply))
                    .isInstanceOf(AuthzException.class);
        }
        try (var ignored = signed(auth, 9, closureOps)) {
            assertThatThrownBy(() -> service.inspectClosure(41, ref, request, reply)).isInstanceOf(AuthzException.class);
        }
        for (var missing : List.of(READ_RECOVERY_SCOPE, AUTHORIZE_PRIVATE_RECEIPT, AUTHORIZE_WORK_RECEIPT)) {
            try (var ignored = signed(auth, 8, closureOps.stream().filter(op -> !op.equals(missing)).toList())) {
                assertThat(assertThrows(AuthzException.class,
                        () -> service.inspectClosure(41, ref, request, reply)).code())
                        .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
            }
        }
        try (var ignored = signed(auth, 8, List.of(ASSIGN))) {
            assertThat(assertThrows(AuthzException.class, () -> service.begin(41, ref)).code())
                    .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
        }
        var last = exerciseSignedWorkflowReceipts(db, clock, auth, ref, closureOps, now.plusSeconds(220));
        try (var reviewer=signed(auth,8,finalizeOps,98,0,"/internal-synthetic/recovery-board-after-receipts",new byte[0],ignored->{})) {
            var department=service.issueDepartmentCase(41,ref);
            var board=service.inspectReadableCaseSources(41,ref,department);
            var marketing=board.sources().stream().filter(row->row.source().equals("MARKETING_WORKFLOW_DRAFTS")).findFirst().orElseThrow();
            assertThat(marketing.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
            assertThat(marketing.items()).hasSize(2);
            assertThat(marketing.items()).allMatch(MarketingHandoffReceiptAudit.SourceItem::received);
            assertThat(marketing.missingRefs()).isEmpty();
            var empty=com.bkanent.marketing.draft.MarketingSaveLineageReader.readReceivableCoverage(db,json,141414,11,8,500);
            assertThat(empty.blocked()).isFalse();
            assertThat(empty.proven()).isEmpty();
            // 未经受管 SAVE 的旧草稿仍属于原人的候选；不能以正向来源查询把它隐藏。
            db.update("""
                    INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision)
                    VALUES ('isolated-legacy-workflow-head',41,1)
                    """);
            db.update("""
                    INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)
                    VALUES ('isolated-legacy-workflow-head',1,?,'{}','{}',CURRENT_TIMESTAMP(6))
                    ""","e".repeat(64));
            try {
                var partial=service.inspectReadableCaseSources(41,ref,department);
                var drafts=partial.sources().stream().filter(row->row.source().equals("MARKETING_WORKFLOW_DRAFTS")).findFirst().orElseThrow();
                assertThat(drafts.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
                assertThat(drafts.items()).isEqualTo(marketing.items());
                assertThat(drafts.missingRefs()).isEmpty();
                assertThat(partial.status()).isEqualTo("INCOMPLETE_INVENTORY");
                assertThat(json.writeValueAsString(partial)).doesNotContain("isolated-legacy-workflow-head");
            } finally {
                db.update("UPDATE marketing_workflow_draft SET owner_user_id=? WHERE content_id='isolated-legacy-workflow-head'",141415L);
            }
            System.out.println("HANDOFF_WORKFLOW_DRAFT_AUTHOR_COMPLETE_SCAN_WITH_LEGACY_GAP_OK");
        }
        if ("1".equals(System.getenv("BK_FULL_AGENT_INFLIGHT_ENUM"))) {
            for (var phase:List.of("unknown","no-receipt","exact","receipt-drift","lease","empty")) {
                try (var reviewer=signed(auth,8,finalizeOps,98,0,"/internal-synthetic/original-inflight-enum",new byte[0],ignored->{})) {
                    var department=service.issueDepartmentCase(41,ref);
                    var namespace="inflight-"+phase;
                    var returned=json.readTree(bridge.resolve("return-in-5").toFile());
                    String task=returned.at("/payload/agentTaskId").textValue();
                    String decision=returned.path("messageId").textValue();
                    var where="UPDATE marketing_workflow_draft_receipt SET request_hash=? WHERE task_id=? AND request_message_id=?";
                    String before=db.queryForObject("SELECT request_hash FROM marketing_workflow_draft_receipt WHERE task_id=? AND request_message_id=?",
                            String.class,task,decision);
                    if (phase.equals("receipt-drift")) assertThat(db.update(where,"0".repeat(64),task,decision)).isOne();
                    try {
                        var board=service.inspectUnifiedWithAgentInFlight(41,ref,department,null,null,null,null,
                                legacy->{
                                    try {
                                        write(bridge.resolve(namespace+".legacy-request"),json.writeValueAsString(legacy));
                                        return json.readValue(await(bridge.resolve(namespace+".legacy-response")).toFile(),
                                                MarketingRecoveryInventoryProof.ResponseProof.class);
                                    } catch (Exception bad) { throw new IllegalStateException(bad); }
                                },null,fresh->{
                                    try {
                                        write(bridge.resolve(namespace+".request"),json.writeValueAsString(fresh));
                                        return json.readValue(await(bridge.resolve(namespace+".response")).toFile(),MarketingRecoveryInventoryProof.InFlightProof.class);
                                    } catch (Exception bad) { throw new IllegalStateException(bad); }
                                });
                        var exact=board.sources().stream().filter(row->row.source().equals("AGENT_ORIGINAL_IN_FLIGHT")).findFirst().orElseThrow();
                        assertThat(exact.coverage()).isEqualTo(switch(phase) {
                            case "exact" -> MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS;
                            case "empty" -> MarketingHandoffReceiptAudit.SourceCoverage.PROVEN_EMPTY;
                            default -> MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN;
                        });
                        // 原保存已表示为本案同版稿，三类实际决定仍是三件独立待办。
                        assertThat(exact.items()).hasSize(phase.equals("exact")?3:0);
                        assertThat(exact.missingRefs()).hasSize(phase.equals("exact")?3:0);
                        assertThat(board.status()).isEqualTo("INCOMPLETE_INVENTORY");
                        assertThat(board.sources().stream().filter(row->row.source().equals("MARKETING_WORKFLOW_DRAFTS"))
                                .findFirst().orElseThrow().items()).isNotEmpty();
                        assertThat(json.writeValueAsString(board)).doesNotContain("handoff-save","handoff-return","fixture-session");
                    } finally {
                        if (phase.equals("receipt-drift")) db.update(where,before,task,decision);
                    }
                }
            }
            System.out.println("HANDOFF_AGENT_INFLIGHT_NATIVE_RECEIPT_RECONCILED_PARTIAL_OK");
        }
        // 撤岗后旧回执和已签发的旧 Agent 证明都不能作为当前交接依据。
        var duty = MarketingHandoffEvidenceLedger.canonicalKey(DUTY, 11, 42);
        var old = station.latest(duty).orElseThrow();
        station.revoke(duty, old.version(), old.subject(), 99, "isolated-recovery-duty-revoked");
        try (var ignored = signed(auth, 8, closureOps)) {
            assertThatThrownBy(() -> service.inspectClosure(41, ref, request, reply)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(() -> new MarketingHandoffReceiptAudit(db, clock).inspect(41, ref))
                    .isInstanceOf(AuthzException.class);
        }
        assertThatThrownBy(() -> accept(auth, new MarketingHandoffItemReceipt(db, clock), 42, 142, last))
                .isInstanceOf(AuthzException.class);
        System.out.println("HANDOFF_WORKFLOW_DRAFT_TWO_REAL_RECEIPTS_AND_REVIEW_OK");
        System.out.println("HANDOFF_MARKETING_SIGNED_RECOVERY_INVENTORY_OK");
        System.out.println("HANDOFF_CLOSURE_DIAGNOSTIC_SEPARATE_SOURCES_OK");
        System.out.println("HANDOFF_AGENT_SAVE_LINKED_TO_ONE_ARCHIVED_WORKFLOW_DRAFT_OK");
        System.out.println("HANDOFF_AGENT_THREE_DECISIONS_LINKED_TO_EXACT_ARCHIVED_DRAFTS_OK");
    }

    private static MarketingHandoffItemReceipt.Intent exerciseSignedWorkflowReceipts(JdbcTemplate db, Clock clock,
            KeyPair auth, MarketingHandoffJointArchive.Ref ref, List<String> closureOps, Instant end) {
        var archive = new MarketingHandoffJointArchive(db, clock);
        var service = new MarketingHandoffItemReceipt(db, clock);
        var audit = new MarketingHandoffReceiptAudit(db, clock);
        MarketingHandoffJointArchive.ReviewEvidence reviewed;
        try (var ignored = signed(auth, 8, closureOps)) {
            reviewed = archive.reviewEvidence(41, ref);
            assertThat(audit.inspect(41, ref)).isEqualTo(new MarketingHandoffReceiptAudit.Result(
                    0, 2, 0, 2, MarketingHandoffIntegrity.Review.INCOMPLETE_INVENTORY));
        }
        assertThat(reviewed.supportedReceiptRefs()).hasSize(2);
        String credential = AuthzCanonicalHash.credentialDigest("isolated-inventory-token");
        var receipts = new java.util.ArrayList<MarketingHandoffItemReceipt.Intent>();
        for (var item : reviewed.frozen().items()) {
            var subject = item.ref().substring("WORKFLOW_DRAFT:".length());
            var target = new MarketingHandoffItemReceipt.Target(ref, 1, 1, 42,
                    MarketingHandoffItemReceipt.Kind.WORKFLOW_DRAFT, subject, item.version());
            var permit = UUID.randomUUID();
            var issue = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,
                    permit, target, end.getEpochSecond(), null);
            var accept = new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.ACCEPT,
                    permit, target, 0, "workflow-draft-receipt:" + subject);
            var bound = new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
            assertThatThrownBy(() -> accept(auth, service, 42, 142, accept)).isInstanceOf(AuthzException.class);
            var path = MarketingHandoffItemReceipt.WORK_PATH;
            try (var ignored = signed(auth, 8, List.of(ASSIGN), 99, 0, path, issue.body(), bound::set)) {
                assertThat(assertThrows(AuthzException.class, () -> service.authorize(issue, bound.get(), credential)).code())
                        .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
            }
            try (var ignored = signed(auth, 8, List.of(AUTHORIZE_WORK_RECEIPT), 99, 0, path, issue.body(), bound::set)) {
                if (!reviewed.supportedReceiptRefs().contains(item.ref())) {
                    assertThat(assertThrows(AuthzException.class, () -> service.authorize(issue, bound.get(), credential)).code())
                            .isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
                    continue;
                }
                service.authorize(issue, bound.get(), credential);
            }
            assertThatThrownBy(() -> accept(auth, service, 43, 143, accept)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(() -> accept(auth, service, 42, 143, accept)).isInstanceOf(AuthzException.class);
            var saved = accept(auth, service, 42, 142, accept);
            assertThat(accept(auth, service, 42, 142, accept)).isEqualTo(saved);
            receipts.add(accept);
            try (var ignored = signed(auth, 8, closureOps)) {
                assertThat(audit.inspect(41, ref)).isEqualTo(new MarketingHandoffReceiptAudit.Result(
                        receipts.size(), 2 - receipts.size(), 0, 2, MarketingHandoffIntegrity.Review.INCOMPLETE_INVENTORY));
            }
        }
        assertThat(receipts).hasSize(2);
        var last = receipts.get(1);
        var content = last.target().subject();
        var revision = db.queryForObject("SELECT current_revision FROM marketing_workflow_draft WHERE content_id=?",
                Long.class, content);
        var edit = "UPDATE marketing_workflow_draft SET current_revision=? WHERE content_id=?";
        db.update(edit, revision + 1, content);
        try {
            assertThatThrownBy(() -> accept(auth, service, 42, 142, last)).isInstanceOf(AuthzException.class);
            try (var ignored = signed(auth, 8, closureOps)) {
                assertThatThrownBy(() -> audit.inspect(41, ref)).isInstanceOf(AuthzException.class);
            }
        } finally {
            db.update(edit, revision, content);
        }
        var reScope = "UPDATE marketing_workflow_draft_save_lineage SET department_id=? WHERE content_id=?";
        assertThat(db.update(reScope, 9, content)).isOne();
        try {
            assertThatThrownBy(() -> accept(auth, service, 42, 142, last)).isInstanceOf(AuthzException.class);
            try (var ignored = signed(auth, 8, closureOps)) {
                assertThatThrownBy(() -> audit.inspect(41, ref)).isInstanceOf(AuthzException.class);
            }
        } finally {
            db.update(reScope, 8, content);
        }
        // 送审不必改稿版；即使归档摘要未变，原签收也不能当成当前可签稿。
        var setReview = "UPDATE marketing_workflow_draft SET active_review_task_id=?,review_expires_at=? WHERE content_id=?";
        db.update(setReview, "isolated-fresh-review", java.sql.Timestamp.from(end), content);
        try {
            assertThatThrownBy(() -> accept(auth, service, 42, 142, last)).isInstanceOf(AuthzException.class);
            try (var ignored = signed(auth, 8, closureOps)) {
                assertThatThrownBy(() -> audit.inspect(41, ref)).isInstanceOf(AuthzException.class);
            }
        } finally {
            db.update(setReview, null, null, content);
        }
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM marketing_handoff_work_receipt
                WHERE item_kind='WORKFLOW_DRAFT' AND receiver_id=42 AND receipt_ref IS NOT NULL
                """, Integer.class)).isEqualTo(2);
        return last;
    }

    private static MarketingHandoffItemReceipt.Receipt accept(KeyPair auth, MarketingHandoffItemReceipt service,
            long user, long broker, MarketingHandoffItemReceipt.Intent accept) {
        var bound = new java.util.concurrent.atomic.AtomicReference<RequestBinding>();
        try (var ignored = signed(auth, 8, List.of(ACCEPT_WORK_RECEIPT), user, broker,
                MarketingHandoffItemReceipt.WORK_PATH, accept.body(), bound::set)) {
            return service.accept(accept, bound.get(), AuthzCanonicalHash.credentialDigest("isolated-inventory-token"));
        }
    }

    private static MarketingHandoffRecoveryInventory.LinkedWorkflowDraft decisionLink(Path bridge, ObjectMapper json,
            String family, int decisionNumber, int receiptNumber, MarketingHandoffRecoveryInventory.Pending pending,
            MarketingHandoffRecoveryInventory.Kind kind) throws Exception {
        var draft = json.readTree(bridge.resolve(family + "-out-3").toFile()).at("/payload/ref");
        var decision = json.readTree(bridge.resolve(family + "-in-" + decisionNumber).toFile()).path("messageId").textValue();
        var receipt = json.readTree(bridge.resolve(family + "-out-" + receiptNumber).toFile()).path("messageId").textValue();
        return new MarketingHandoffRecoveryInventory.LinkedWorkflowDraft(new MarketingHandoffRecoveryInventory.DraftVersion(
                draft.path("contentId").textValue(), draft.path("revision").longValue(), draft.path("contentHash").textValue()),
                List.of(new MarketingHandoffRecoveryInventory.LinkedCommand(pending, kind, decision, receipt)));
    }

    private static Path await(Path file) throws Exception {
        for (int attempt = 0; attempt < 350 && !Files.exists(file); attempt++) Thread.sleep(200);
        return file;
    }

    private static void write(Path file, String text) throws Exception {
        var temp = Files.createTempFile(file.getParent(), "market-inventory-", ".tmp");
        Files.writeString(temp, text);
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
    }

    private static AuthzRequestScope.Scope signed(KeyPair key, long department, List<String> operations) {
        return signed(key, department, operations, 99, 0, "/internal-synthetic/handoff-recovery",
                new byte[0], ignored -> { });
    }

    private static AuthzRequestScope.Scope signed(KeyPair key, long department, List<String> operations, long userId,
            long broker, String path, byte[] body, java.util.function.Consumer<RequestBinding> capture) {
        String user = Long.toString(userId);
        String service = "marketing-content-service";
        String token = "isolated-inventory-token";
        String keyId = "isolated-inventory-auth";
        var ops = operations.stream().sorted().toList();
        var business = new java.util.HashMap<>(Map.of(AuthzContract.COMPANY_IDENTITY, 11L, AuthzContract.DEPARTMENT_IDENTITY, department));
        if (broker > 0) business.put("BROKER", broker);
        var now = Instant.now();
        var seconds = now.getEpochSecond();
        var bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String digest = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", service, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, digest, digest, nonce, seconds, seconds + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(user, 1, 1, true, ops, null, business,
                AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(user, 1, 0, hash, ops, service, binding.requestId(),
                null, null, digest, AuthzCanonicalHash.resolveRequestHash(token, binding), nonce, seconds, seconds + 60,
                seconds + 60, business, AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(user, 1, 0, AuthorizationStatus.ACTIVE, hash, seconds,
                seconds + 30, nonce, AuthzContract.ALGORITHM, keyId, null), key.getPrivate());
        capture.accept(binding);
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, token, service,
                "POST", path, null, body, Map.of(keyId, key.getPublic()), now);
    }
}
