package com.bkanent.listing.service;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 本房签约批准、原结束及真实性复挂牌时序真源；预约和实际带看共享证据，不用当前挂牌猜历史。 */
final class ListingViewingSaleCycles {
    private ListingViewingSaleCycles(){}
    record Cycle(String signingId,String approvalId,long approvedMs,long listedVersion,
                 Long endedMs,Long restoredMs,boolean active) {}

    static List<Cycle> read(JdbcTemplate jdbc,long listing,long currentVersion){
        var rows=jdbc.query("""
            SELECT a.signing_id,a.approval_id,a.approved_ms,a.listing_version,a.revision_after,
              r.signing_id,r.status,r.registration_revision,d.draft_id,h.hold_id,
              t.termination_id,t.terminated_ms,t.revision_after,c.completion_id,
              e.confirmation_id,e.effected_ms,e.revision_after,e.status_record_id,e.listing_version_after
            FROM listing_signing_approval a
            LEFT JOIN listing_signing_registration r ON r.signing_id=a.signing_id AND r.initial_hold_id=a.hold_id
            LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=a.listing_id AND d.actor_user_id=r.actor_user_id
            LEFT JOIN listing_signing_primary_hold h ON h.listing_id=a.listing_id AND h.signing_id=a.signing_id AND h.hold_id=a.hold_id
            LEFT JOIN listing_transfer_termination t ON t.listing_id=a.listing_id AND t.approval_id=a.approval_id
              AND t.signing_id=a.signing_id AND t.released_hold_id=a.hold_id
              AND t.revision_before=a.revision_after AND t.revision_after=t.revision_before+1 AND t.terminated_ms>=a.approved_ms
            LEFT JOIN listing_transfer_completion c ON c.listing_id=a.listing_id AND c.signing_id=a.signing_id
              AND c.approval_id=a.approval_id AND c.hold_id=a.hold_id AND c.signing_revision=a.revision_after
              AND c.confirmed_ms>=a.approved_ms
            LEFT JOIN listing_transfer_void_effect e ON e.listing_id=a.listing_id AND e.approval_id=a.approval_id
              AND e.signing_id=a.signing_id AND e.released_hold_id=a.hold_id AND e.completion_id=c.completion_id
              AND e.revision_before=a.revision_after AND e.revision_after=e.revision_before+1
              AND e.listing_version_after=e.listing_version_before+1 AND e.effected_ms>=c.confirmed_ms
              AND EXISTS(SELECT 1 FROM listing_transfer_void_confirmation f
                JOIN listing_status_record v ON v.id=e.status_record_id AND v.listing_id=e.listing_id
                  AND v.action='TRANSFER_VOID_OFFLINE' AND v.to_status='OFFLINE' AND v.from_status IN ('ON_SALE','SOLD')
                  AND v.request_id=f.confirmation_id AND v.operator_user_id=f.reviewer_user_id
                WHERE f.confirmation_id=e.confirmation_id AND f.completion_id=c.completion_id
                  AND f.proposer_user_id<>f.reviewer_user_id AND f.confirmed_ms>=c.confirmed_ms
                  AND e.effected_ms>=f.confirmed_ms)
            WHERE a.listing_id=?
            ORDER BY a.approved_ms,a.approval_id
            """,(r,n)->new Raw(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5),
                    r.getString(6),r.getString(7),r.getObject(8,Long.class),r.getString(9),r.getString(10),
                    r.getString(11),r.getObject(12,Long.class),r.getObject(13,Long.class),r.getString(14),
                    r.getString(15),r.getObject(16,Long.class),r.getObject(17,Long.class),r.getObject(18,Long.class),
                    r.getObject(19,Long.class)),listing);
        // 孤立办结不能冒充真实原批准或已恢复的挂牌周期。
        var orphan=jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                WHERE d.listing_id=? AND r.status='APPROVED' AND NOT EXISTS(SELECT 1 FROM listing_signing_approval a
                  JOIN listing_signing_primary_hold h ON h.hold_id=a.hold_id AND h.signing_id=a.signing_id AND h.listing_id=a.listing_id
                  WHERE a.listing_id=d.listing_id AND a.signing_id=r.signing_id AND a.hold_id=r.initial_hold_id
                    AND a.revision_after=r.registration_revision))
              OR EXISTS(SELECT 1 FROM listing_transfer_completion c WHERE c.listing_id=?
              AND NOT EXISTS(SELECT 1 FROM listing_signing_approval a WHERE a.listing_id=c.listing_id
                AND a.approval_id=c.approval_id AND a.signing_id=c.signing_id AND a.hold_id=c.hold_id
                AND a.revision_after=c.signing_revision AND a.approved_ms<=c.confirmed_ms))
            """,Boolean.class,listing,listing);
        if(!Boolean.FALSE.equals(orphan))throw unavailable();
        var cycles=new ArrayList<Cycle>();
        Cycle previous=null;
        for(var row:rows){
            if(row.signingId()==null||row.approvalId()==null||row.approved()<=0||row.version()<0||row.version()>currentVersion
                    ||row.registration()==null||row.draft()==null||row.revision()==null)throw unavailable();
            boolean active="APPROVED".equals(row.status())&&row.hold()!=null&&row.revision()==row.approvalRevision();
            boolean terminated=row.termination()!=null&&row.ended()!=null&&row.endedRevision()!=null&&row.completion()==null;
            boolean voided=row.voidId()!=null&&row.voidMs()!=null&&row.voidRevision()!=null&&row.voidRecord()!=null&&row.voidVersion()!=null;
            Long ended=null,restored=null;
            if(active){
                if(terminated||voided)throw unavailable();
            }else{
                if(!"CANCELLED".equals(row.status())||row.hold()!=null||terminated==voided
                        ||(terminated? !row.revision().equals(row.endedRevision()):!row.revision().equals(row.voidRevision())))
                    throw unavailable();
                ended=terminated?row.ended():row.voidMs();
                restored=recoveryAfter(jdbc,listing,currentVersion,ended,voided?row.voidRecord():null,
                        voided?row.voidVersion():null);
            }
            // 同一房源的真实批准窗口不得互相覆盖。
            if(previous!=null&&(previous.active()||previous.endedMs()==null||row.approved()<previous.endedMs()))
                throw unavailable();
            var cycle=new Cycle(row.signingId(),row.approvalId(),row.approved(),row.version(),ended,restored,active);
            cycles.add(cycle);previous=cycle;
        }
        return List.copyOf(cycles);
    }

    /** 各入口共用真实 RELIST 审核与上架流水；作废必须绑定该次确切下架锚点。 */
    private static Long recoveryAfter(JdbcTemplate jdbc,long listing,long version,long endedMs,Long voidRecord,Long voidVersion){
        var dates=jdbc.query("""
            SELECT v.decided_at
            FROM listing_application a
            JOIN listing_application_review v ON a.application_id=v.application_id AND a.listing_id=v.listing_id
              AND a.submitted_version=v.reviewed_submitted_version AND v.resulting_version=a.submitted_version+1
            JOIN listing_status_record s ON s.id=v.status_record_id AND s.listing_id=v.listing_id
              AND s.request_id=v.review_id AND s.operator_user_id=v.reviewer_user_id
            WHERE a.listing_id=? AND a.type='RELIST' AND a.status='APPROVED'
              AND v.decision='APPROVE' AND v.application_status='APPROVED' AND v.listing_status='ON_SALE'
              AND s.action='LISTING_APPROVED' AND s.from_status='OFFLINE' AND s.to_status='ON_SALE'
              AND v.decided_at>? AND v.resulting_version<=?
              AND (? IS NULL OR (a.delist_record_id=? AND a.submitted_version>=? AND s.id>?))
            ORDER BY v.decided_at,v.resulting_version,v.review_id LIMIT 1
            """,(r,n)->{
                Instant t=r.getTimestamp(1).toInstant();
                // 实际发生时点只到毫秒；微秒审核落在该毫秒之后时不可提前放行。
                return Math.addExact(t.toEpochMilli(),t.getNano()%1_000_000==0?0:1);
            },listing,Timestamp.from(Instant.ofEpochMilli(endedMs)),version,voidRecord,voidRecord,voidVersion,voidRecord);
        return dates.isEmpty()?null:dates.get(0);
    }

    static boolean allRestored(List<Cycle> cycles){
        Cycle previous=null;
        for(var c:cycles){
            if(previous!=null&&(previous.restoredMs()==null||previous.restoredMs()>c.approvedMs()))return false;
            if(c.active()||c.restoredMs()==null)return false;
            previous=c;
        }
        return !cycles.isEmpty()&&previous.restoredMs()<=System.currentTimeMillis();
    }

    private record Raw(String signingId,String approvalId,long approved,long version,long approvalRevision,String registration,
                       String status,Long revision,String draft,String hold,String termination,Long ended,Long endedRevision,
                       String completion,String voidId,Long voidMs,Long voidRevision,Long voidRecord,Long voidVersion){}
    static RagException unavailable(){return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
}
