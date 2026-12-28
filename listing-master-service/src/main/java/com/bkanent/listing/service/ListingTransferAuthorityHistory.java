package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzRequestScope;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.HexFormat;
import java.util.List;

/** 保存现行原动作实际获准的授权版本，不存访问令牌、签名或认证头；录入与原决定同事务。 */
final class ListingTransferAuthorityHistory {
    enum Action {
        SUBMIT(ListingTransferEvidenceService.OPERATION),RETURN(ListingTransferCompletionService.RETURN),
        COMPLETE(ListingTransferCompletionService.CONFIRM),TERMINATE(ListingTransferCompletionService.TERMINATE);
        final String operation;
        Action(String operation){this.operation=operation;}
    }
    public record Entry(String actionId,String action,long actorUserId,Long companyId,Long brokerId,long permissionRevision,
                        long credentialEpoch,String permissionHash,String operation,long recordedMs){}
    static void record(JdbcTemplate jdbc,Action action,String actionId,long listing,String signing,long at){
        AuthzRequestScope.requireOperation(action.operation);
        var context=AuthzRequestScope.requireCurrent().context();
        jdbc.update("""
            INSERT INTO listing_transfer_action_authority(action_id,action_kind,listing_id,signing_id,actor_user_id,company_id,broker_id,
              permission_revision,credential_epoch,permission_hash,signed_operation,recorded_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """,actionId,action.name(),listing,signing,AuthzRequestScope.actorId(),context.companyId(),
            AuthzRequestScope.businessIdentity("BROKER"),context.permissionRevision(),context.credentialEpoch(),
            HexFormat.of().parseHex(context.permissionHash()),action.operation,at);
    }
    static List<Entry> read(JdbcTemplate jdbc,long listing,String signing){
        // 旧记录没有可信快照就不生成；只返回精确原动作，不从当前角色猜历史。
        return jdbc.query("""
            SELECT h.action_id,h.action_kind,h.actor_user_id,h.company_id,h.broker_id,h.permission_revision,h.credential_epoch,
                   h.permission_hash,h.signed_operation,h.recorded_ms
            FROM listing_transfer_action_authority h WHERE h.listing_id=? AND h.signing_id=? AND (
              (h.action_kind='SUBMIT' AND EXISTS(SELECT 1 FROM listing_transfer_submission s WHERE s.submission_id=h.action_id AND s.listing_id=h.listing_id AND s.signing_id=h.signing_id AND s.actor_user_id=h.actor_user_id))
              OR (h.action_kind='RETURN' AND EXISTS(SELECT 1 FROM listing_transfer_return s WHERE s.return_id=h.action_id AND s.listing_id=h.listing_id AND s.signing_id=h.signing_id AND s.actor_user_id=h.actor_user_id))
              OR (h.action_kind='COMPLETE' AND EXISTS(SELECT 1 FROM listing_transfer_completion s WHERE s.completion_id=h.action_id AND s.listing_id=h.listing_id AND s.signing_id=h.signing_id AND s.actor_user_id=h.actor_user_id))
              OR (h.action_kind='TERMINATE' AND EXISTS(SELECT 1 FROM listing_transfer_termination s WHERE s.termination_id=h.action_id AND s.listing_id=h.listing_id AND s.signing_id=h.signing_id AND s.actor_user_id=h.actor_user_id)))
            ORDER BY h.recorded_ms,h.action_id
            """,(r,n)->new Entry(r.getString(1),r.getString(2),r.getLong(3),r.getObject(4,Long.class),r.getObject(5,Long.class),
            r.getLong(6),r.getLong(7),HexFormat.of().formatHex(r.getBytes(8)),r.getString(9),r.getLong(10)),listing,signing);
    }
}
