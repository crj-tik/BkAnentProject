package com.bkanent.marketing.campaign;

import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.State;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Target;
import com.fasterxml.jackson.databind.ObjectMapper;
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
            items.add(new Item(row.target(), kind, finding));
        }
        return List.copyOf(items);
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
    public record Item(Target target, Kind kind, Finding finding) { }
}
