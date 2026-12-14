package com.bkanent.marketing.handoff;

import static com.bkanent.common.authz.MarketingHandoffOperations.ASSIGN;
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
            assertThatThrownBy(() -> service.inspectClosure(41, ref, service.begin(41, ref), reply))
                    .isInstanceOf(AuthzException.class);
            assertThat(assertThrows(AuthzException.class, () -> service.inspectClosure(41, ref, request, null)).code())
                    .isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            assertThat(assertThrows(AuthzException.class, () -> service.inspect(41, ref, request, null)).code())
                    .isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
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
        // 撤岗后已签发的旧 Agent 证明也不能读成新的有效交接盘点。
        var duty = MarketingHandoffEvidenceLedger.canonicalKey(DUTY, 11, 42);
        var old = station.latest(duty).orElseThrow();
        station.revoke(duty, old.version(), old.subject(), 99, "isolated-recovery-duty-revoked");
        try (var ignored = signed(auth, 8, closureOps)) {
            assertThatThrownBy(() -> service.inspectClosure(41, ref, request, reply)).isInstanceOf(AuthzException.class);
        }
        System.out.println("HANDOFF_MARKETING_SIGNED_RECOVERY_INVENTORY_OK");
        System.out.println("HANDOFF_CLOSURE_DIAGNOSTIC_SEPARATE_SOURCES_OK");
        System.out.println("HANDOFF_AGENT_SAVE_LINKED_TO_ONE_ARCHIVED_WORKFLOW_DRAFT_OK");
        System.out.println("HANDOFF_AGENT_THREE_DECISIONS_LINKED_TO_EXACT_ARCHIVED_DRAFTS_OK");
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
        String user = "99";
        String service = "marketing-content-service";
        String token = "isolated-inventory-token";
        String keyId = "isolated-inventory-auth";
        var ops = operations.stream().sorted().toList();
        var business = Map.of(AuthzContract.COMPANY_IDENTITY, 11L, AuthzContract.DEPARTMENT_IDENTITY, department);
        var now = Instant.now();
        var seconds = now.getEpochSecond();
        var bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String path = "/internal-synthetic/handoff-recovery";
        var body = new byte[0];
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
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, token, service,
                "POST", path, null, body, Map.of(keyId, key.getPublic()), now);
    }
}
