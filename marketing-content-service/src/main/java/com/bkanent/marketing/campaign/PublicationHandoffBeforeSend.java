package com.bkanent.marketing.campaign;

import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.State;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 内部只读候选核对。不得把冻结证据解释为用户确认、用权或实际投递。 */
public final class PublicationHandoffBeforeSend {
    private PublicationHandoffBeforeSend() { }

    public static List<Item> diagnose(JdbcTemplate jdbc, ObjectMapper json, long outgoing, long department,
            long asOfMillis, List<PublicationHandoffQueueLedger.Item> listing, List<PublicationHandoffCaseLedger.Item> cases) {
        var items = new ArrayList<Item>();
        for (var row : listing) {
            if (row.attempt() != null || row.state() != State.WAITING_RECHECK) continue;
            if (row.plans().size() != 1) {
                items.add(new Item(row.target(), Kind.LISTING, Finding.AMBIGUOUS_TARGET));
                continue;
            }
            var plan = row.plans().get(0);
            var finding = !activeBinding(jdbc, row.target(), department, plan.bindingVersion())
                    ? Finding.BINDING_CHANGED : listingFrozen(jdbc, json, outgoing, department, asOfMillis, row.target(), plan)
                        ? Finding.FROZEN_EVIDENCE_MATCHED : Finding.NEEDS_FROZEN_EVIDENCE;
            items.add(new Item(row.target(), Kind.LISTING, finding));
        }
        for (var row : cases) {
            if (row.attempt() != null || row.state() != State.WAITING_RECHECK) continue;
            if (row.decisions().size() != 1) {
                items.add(new Item(row.target(), Kind.CASE, Finding.AMBIGUOUS_TARGET));
                continue;
            }
            var decision = row.decisions().get(0);
            var kind = decision.mode() == PublicationHandoffCaseLedger.ImageMode.GROUP ? Kind.CASE_GROUP : Kind.CASE_SINGLE;
            var finding = !activeBinding(jdbc, row.target(), department, decision.bindingVersion())
                    ? Finding.BINDING_CHANGED : PublicationHandoffCaseLedger.hasExactFrozenDecisionImages(jdbc, decision)
                        ? Finding.FROZEN_EVIDENCE_MATCHED : Finding.NEEDS_FROZEN_EVIDENCE;
            var authority = finding == Finding.FROZEN_EVIDENCE_MATCHED
                    ? PublicationHandoffCaseAuthorityRead.inspect(jdbc, outgoing, row.target(), decision, asOfMillis) : null;
            items.add(new Item(row.target(), kind, finding, authority));
        }
        return List.copyOf(items);
    }

    public static boolean permitsTransferCheck(JdbcTemplate jdbc, long outgoing, long department,
            long asOfMillis, PublicationHandoffCaseLedger.Item row) {
        if (!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(
                TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || row.attempt() != null || row.state() != State.WAITING_RECHECK || row.decisions().size() != 1
                || !VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(row.target().platform())) return false;
        var decision = row.decisions().get(0);
        // 只要原逻辑目标已有任意尝试，不按状态或单、双图入口挑选可重投的一条。
        if (!Integer.valueOf(0).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_publication_delivery_attempt
                WHERE platform=? AND account_id=? AND content_id=?
                """, Integer.class, row.target().platform(), row.target().accountId(), row.target().contentId()))) return false;
        if (row.transferSource() == null || !activeBinding(jdbc, row.target(), department, decision.bindingVersion())
                || !PublicationHandoffCaseLedger.hasExactFrozenDecisionImages(jdbc, decision)) return false;
        // 原稿头与终审稿版必须仍指向同一 Listing；不能用换过来源的稿头申请核对。
        if (!Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_trade_draft
                WHERE draft_id=? AND actor_user_id=? AND current_revision=?
                  AND marketing_use='COMPLETED_CASE' AND source_system='legacy-local' AND source_id=?
                """, Integer.class, row.target().contentId(), outgoing, decision.draftRevision(),
                Long.toString(row.transferSource().listingId())))) return false;
        if (decision.mode() == PublicationHandoffCaseLedger.ImageMode.SINGLE
                && !Integer.valueOf(1).equals(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_case_final_approval f
                    JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id
                        AND p.actor_user_id=f.owner_user_id AND p.draft_id=f.draft_id AND p.revision=f.revision
                    JOIN marketing_trade_image_candidate i ON i.candidate_id=p.candidate_id
                        AND i.actor_user_id=f.owner_user_id AND i.draft_id=f.draft_id AND i.revision=f.revision
                    WHERE f.decision_id=? AND i.content_digest=? AND i.listing_version=? AND i.basis_ref=?
                    """, Integer.class, decision.decisionId(), java.util.HexFormat.of().parseHex(decision.contentDigest()),
                    "listing-v" + row.transferSource().listingVersion(), row.transferSource().basis()))) return false;
        // 终审时点的双图旧证明只能支撑提出新核对，不能直接抵消现在的过户核验。
        var authority = PublicationHandoffCaseAuthorityRead.inspect(jdbc, outgoing, row.target(), decision, asOfMillis);
        return authority == CaseAuthority.REQUIRES_CURRENT_TRANSFER || authority == CaseAuthority.HISTORICAL_TRANSFER_ONLY;
    }

    public static Optional<String> listingWaitingSubject(PublicationHandoffQueueLedger.Item item) {
        if (item.attempt() != null || item.state() != State.WAITING_RECHECK || item.plans().size() != 1
                || !VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(item.target().platform())) return Optional.empty();
        String ref = item.plans().get(0).planId();
        return ref != null && ref.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                ? Optional.of(ref) : Optional.empty();
    }

    public static boolean matchesListingWaitingReceipt(JdbcTemplate jdbc, ObjectMapper json, long outgoing,
            long department, PublicationHandoffQueueLedger.Item item, boolean lock) {
        if (listingWaitingSubject(item).isEmpty()) return false;
        var plan = item.plans().get(0);
        var target = item.target();
        if (lock) {
            // 与正式确认持同一原任务锁，再按数据库时点排除过期或已起尝试；签收不写计划和消息。
            if (!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(
                    TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                    || !jdbc.queryForList("""
                        SELECT task_id FROM marketing_publication_workflow
                        WHERE task_id=? AND actor_user_id=? AND department_id=? FOR UPDATE
                        """, String.class, plan.taskId(), outgoing, department).equals(List.of(plan.taskId()))) return false;
        }
        var now = Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class)).toInstant();
        if (now.toEpochMilli() >= plan.expiresMs() || !activeBinding(jdbc, target, department, plan.bindingVersion())
                || !PublicationHandoffQueueLedger.currentWaitingPlan(jdbc, outgoing, department, now, item)
                || !listingFrozen(jdbc, json, outgoing, department, now.toEpochMilli(), target, plan)) return false;
        var raw = jdbc.queryForObject("SELECT frozen_state_json FROM marketing_publication_workflow WHERE task_id=?",
                String.class, plan.taskId());
        try {
            var frozen = json.readTree(raw);
            var view = (ObjectNode) frozen.path("view").deepCopy();
            ((ObjectNode) view.path("ref")).remove("snapshotHash");
            var source = json.createObjectNode().put("bindingVersion", plan.bindingVersion())
                    .put("expiresMs", plan.expiresMs()).put("deliveryMode", "ROCKETMQ");
            source.set("plan", view);
            source.set("rights", frozen.path("rightIds"));
            if (!plan.snapshotHash().equals(CampaignHash.sha256(CampaignHash.canonicalJson(
                    json.convertValue(source, Map.class), json)))) return false;
            return exactOriginalAuthority(jdbc, json, outgoing, department, target, plan, frozen);
        } catch (JsonProcessingException | IllegalArgumentException | IllegalStateException malformed) {
            return false;
        }
    }

    private static boolean exactOriginalAuthority(JdbcTemplate jdbc, ObjectMapper json, long outgoing, long department,
            Target target, PublicationHandoffQueueLedger.Plan plan, com.fasterxml.jackson.databind.JsonNode frozen) {
        var channels = jdbc.query("""
                SELECT c.external_user_id,c.endpoint_key FROM marketing_department_channel c
                JOIN marketing_department_channel_grant g ON g.account_id=c.account_id AND g.binding_version=c.binding_version
                WHERE c.account_id=? AND c.department_id=? AND c.binding_version=? AND c.active=1
                  AND g.actor_user_id=? AND g.active=1 AND g.operation='PUBLISH'
                """, (r, n) -> new DepartmentPublicationAuthority.Channel(target.accountId(), department, r.getString(1),
                r.getString(2), plan.bindingVersion(), true), target.accountId(), department, plan.bindingVersion(), outgoing);
        if (channels.size() != 1 || !Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_workflow_draft d JOIN marketing_workflow_draft_approval a
                    ON a.content_id=d.content_id AND a.revision_no=d.current_revision AND a.owner_user_id=d.owner_user_id
                WHERE d.content_id=? AND d.current_revision=? AND d.owner_user_id=?
                """, Integer.class, target.contentId(), plan.contentRevision(), outgoing))) return false;
        // 复用审批内容的原账源，不把冻结 JSON、别人的稿版或历史审批当作新的发布许可。
        var approved = new ApprovedPublicationContent(jdbc, json)
                .find(frozen.at("/view/approvedDraft/draft/ref"), channels.get(0));
        if (approved == null || !approved.approvedDraft().equals(frozen.at("/view/approvedDraft"))) return false;
        var rights = frozen.path("rightIds").valueStream().map(node -> node.textValue()).toList();
        if (new HashSet<>(rights).size() != rights.size()) return false;
        var matchedRights = new HashSet<String>();
        for (var use : approved.uses()) {
            var exact = jdbc.query("""
                    SELECT r.right_id,r.content_id,r.content_hash,r.image_uuid,r.image_hash
                    FROM marketing_publication_right r
                    JOIN marketing_draft_image_publication p ON p.image_uuid=r.image_uuid
                      AND p.image_revision=r.image_version AND p.image_hash=r.image_hash
                    WHERE r.account_id=? AND r.binding_version=? AND r.content_id=? AND r.content_revision=?
                      AND r.content_hash=? AND r.image_uuid=? AND r.image_version=? AND r.image_hash=?
                      AND r.purpose='SALES_PROMOTION' AND r.revoked_at IS NULL
                    """, (rs, n) -> use.contentId().equals(rs.getString(2)) && use.contentHash().equals(rs.getString(3))
                            && use.imageUuid().equals(rs.getString(4)) && use.imageHash().equals(rs.getString(5))
                                ? rs.getString(1) : "", target.accountId(), plan.bindingVersion(), use.contentId(),
                    use.contentRevision(), use.contentHash(), use.imageUuid(), use.imageVersion(), use.imageHash())
                    .stream().filter(rights::contains).toList();
            // 新覆盖许可不替代原冻结许可；当前图版、原授权和实际原作者必须逐项吻合。
            if (exact.size() != 1 || !matchedRights.add(exact.get(0))) return false;
        }
        return matchedRights.equals(new HashSet<>(rights));
    }

    private static boolean activeBinding(JdbcTemplate jdbc, Target target, long department, long binding) {
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_department_channel c
                JOIN marketing_campaign_account a ON a.id=c.account_id AND a.active=1 AND a.data_mode='REAL'
                    AND a.platform='XIAOHONGSHU' AND a.external_account_ref=c.external_user_id
                WHERE c.account_id=? AND c.department_id=? AND c.binding_version=? AND c.active=1
                """, Integer.class, target.accountId(), department, binding));
    }

    private static boolean listingFrozen(JdbcTemplate jdbc, ObjectMapper json, long outgoing, long department, long asOfMillis, Target target,
            PublicationHandoffQueueLedger.Plan plan) {
        // 仅来自在售原任务的冻结事实；不创建补充计划，也不读待确认载荷或会话。
        var raw = jdbc.queryForList("""
                SELECT frozen_state_json FROM marketing_publication_workflow
                WHERE task_id=? AND actor_user_id=? AND department_id=? AND stage='WAITING_CONFIRM'
                  AND expires_ms=? AND expires_ms>?
                """, String.class, plan.taskId(), outgoing, department, plan.expiresMs(), asOfMillis);
        if (raw.size() != 1 || !PublicationWaitingQuery.frozenQueuePlanMatches(json, raw.get(0), department,
                target.accountId(), plan.bindingVersion(), plan.planId(), plan.planVersion(), plan.snapshotHash(),
                target.contentId(), plan.contentRevision(), plan.contentHash())) return false;
        var indexed = jdbc.query("""
                SELECT image_uuid,image_revision,image_hash FROM marketing_publication_plan_image_ref
                WHERE task_id=? AND actor_user_id=? AND department_id=? AND account_id=? AND binding_version=?
                  AND platform=? AND plan_id=? AND plan_version=? AND snapshot_hash=?
                  AND content_id=? AND content_revision=? AND content_hash=? LIMIT 10
                """, (rs, n) -> new Image(rs.getString(1), rs.getLong(2), rs.getString(3)), plan.taskId(), outgoing,
                department, target.accountId(), plan.bindingVersion(), target.platform(), plan.planId(),
                plan.planVersion(), plan.snapshotHash(), target.contentId(), plan.contentRevision(), plan.contentHash());
        try {
            var stored = json.readTree(raw.get(0));
            var assets = stored.at("/view/approvedDraft/draft/assetRefs");
            var rights = stored.path("rightIds");
            if (!assets.isArray() || !rights.isArray() || assets.isEmpty() || assets.size() > 9
                    || rights.size() != assets.size() || indexed.size() != assets.size()
                    || rights.valueStream().anyMatch(id -> !id.isTextual() || id.textValue().isBlank())) return false;
            var exact = new HashSet<Image>();
            var ids = new HashSet<String>();
            for (var asset : assets) {
                var id = asset.path("assetId").textValue();
                var version = asset.path("version");
                var hash = asset.path("contentHash").textValue();
                if (id == null || !ids.add(id) || !version.isIntegralNumber() || !version.canConvertToLong()
                        || version.longValue() < 1 || hash == null || !hash.matches("[a-f0-9]{64}")) return false;
                exact.add(new Image(id, version.longValue(), hash));
            }
            // 冻结图料的身份与版号跟索引逐项吻合；不查它们是否已经获准发布。
            return exact.equals(new HashSet<>(indexed));
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }

    private record Image(String id, long version, String hash) { }

    public enum Kind { LISTING, CASE_SINGLE, CASE_GROUP, CASE }
    public enum Finding { FROZEN_EVIDENCE_MATCHED, NEEDS_FROZEN_EVIDENCE, BINDING_CHANGED, AMBIGUOUS_TARGET }
    public enum CaseAuthority {
        ORIGINAL_GRANT_MISSING, ORIGINAL_RIGHTS_OR_IMAGES_CHANGED, REQUIRES_CURRENT_TRANSFER,
        HISTORICAL_TRANSFER_ONLY, HISTORICAL_TRANSFER_UNVERIFIED
    }
    public record Item(Target target, Kind kind, Finding finding, CaseAuthority caseAuthority) {
        Item(Target target, Kind kind, Finding finding) { this(target, kind, finding, null); }
    }
}
