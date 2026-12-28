package com.bkanent.listing.service;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 房源权威实看时点判定；不授予组织带看、预约或推荐资格，调用方须独立核验买方与经办。 */
@Service
public final class ListingActualViewingEligibility {
    private final JdbcTemplate jdbc;
    public ListingActualViewingEligibility(JdbcTemplate jdbc){this.jdbc=jdbc;}

    public Result check(long listingId,long occurredMs){
        if(listingId<=0||occurredMs<=0||occurredMs>System.currentTimeMillis())throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        try{
            var row=read(listingId);
            var cycles=ListingViewingSaleCycles.read(jdbc,listingId,row.version());
            var last=cycles.isEmpty()?null:cycles.get(cycles.size()-1);
            // 当前批准必须对应本房原主位的确切批准，缺失事实不得推断为在售。
            if("APPROVED".equals(row.signingStatus())&&(last==null||!last.active()))throw ListingViewingSaleCycles.unavailable();
            if(last!=null&&last.active()&&!"APPROVED".equals(row.signingStatus()))throw ListingViewingSaleCycles.unavailable();
            if(cycles.isEmpty()){
                if(!"ON_SALE".equals(row.status()))throw forbidden();
                return result(listingId,row.version(),occurredMs,Disposition.ON_SALE_AT_CHECK);
            }
            ListingViewingSaleCycles.Cycle previous=null;
            for(var cycle:cycles){
                if(previous!=null&&(previous.restoredMs()==null||previous.restoredMs()>cycle.approvedMs())){
                    // 前一周期恢复缺证，后批准不能补造可计数的新在售期间。
                    if(occurredMs>=previous.endedMs())throw conflict();
                }
                if(occurredMs<cycle.approvedMs()){
                    if(previous!=null){
                        if(previous.restoredMs()==null||previous.restoredMs()>System.currentTimeMillis())throw conflict();
                        // 此前停挂牌间隙真实发生，只有原周期完成真实复挂牌才能补登；保留原时点、单列分类。
                        if(occurredMs<previous.restoredMs())
                            return result(listingId,row.version(),occurredMs,Disposition.RELISTED_GAP_VIEWING);
                    }
                    return result(listingId,row.version(),occurredMs,Disposition.BEFORE_SIGNING_APPROVAL);
                }
                if(cycle.active()||occurredMs<cycle.endedMs()){
                    // 严格按该时点所属原批准窗口的北京自然日，后来的终止/作废不改变原事实。
                    var basis=chinaDay(occurredMs).equals(chinaDay(cycle.approvedMs()))
                            ?Disposition.SIGNING_APPROVAL_DAY:Disposition.AFTER_SIGNING_APPROVAL_DAY_ANOMALY;
                    return result(listingId,row.version(),occurredMs,basis);
                }
                previous=cycle;
            }
            // 最新结束之后不以挂牌字段恢复正常计数，必须出现真实复挂牌且实际发生时点不早于它。
            if(previous==null||previous.restoredMs()==null||previous.restoredMs()>System.currentTimeMillis())throw conflict();
            // 复挂牌前一律拒写；恢复后允许按原实际发生日补登记，绝不把停挂牌间隙说成当时在售。
            if(occurredMs<previous.restoredMs())
                return result(listingId,row.version(),occurredMs,Disposition.RELISTED_GAP_VIEWING);
            if(!"ON_SALE".equals(row.status()))throw forbidden();
            return result(listingId,row.version(),occurredMs,Disposition.ON_SALE_AT_CHECK);
        }catch(DataAccessException unavailable){throw ListingViewingSaleCycles.unavailable();}
    }

    /** 临客版本发现只返确切原房引用，不给可预约或可登记的肯定结论；非在售须有明确原批准。 */
    public boolean hasVerifiedApprovalHistory(long listingId,long expectedVersion){
        try{
            var row=read(listingId);
            return row.version()==expectedVersion&&!ListingViewingSaleCycles.read(jdbc,listingId,row.version()).isEmpty();
        }catch(DataAccessException unavailable){throw ListingViewingSaleCycles.unavailable();}
    }
    private Current read(long listingId){
        var rows=jdbc.query("""
            SELECT l.status,l.version,h.hold_id,CASE WHEN d.draft_id IS NOT NULL THEN r.status END
            FROM listing_info l
            LEFT JOIN listing_signing_primary_hold h ON h.listing_id=l.id
            LEFT JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
            LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=l.id
            WHERE l.id=? AND l.deleted=0
            """,(r,n)->new Current(r.getString(1),r.getObject(2,Long.class),r.getString(3)!=null,r.getString(4)),listingId);
        if(rows.isEmpty())throw forbidden();
        var row=rows.get(0);
        if(rows.size()!=1||row.version()==null||row.version()<0||
                (row.hasHold()&&!("APPROVED".equals(row.signingStatus())||"PENDING_REVIEW".equals(row.signingStatus())
                    ||"CORRECTION_REQUIRED".equals(row.signingStatus()))))throw ListingViewingSaleCycles.unavailable();
        return row;
    }
    private static Result result(long listing,long version,long occurred,Disposition disposition){return new Result(listing,version,occurred,disposition);}
    private static RagException forbidden(){return new RagException(RagErrorCode.FORBIDDEN);}
    private static RagException conflict(){return new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);}
    private static java.time.LocalDate chinaDay(long time){return java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();}
    public enum Disposition { ON_SALE_AT_CHECK, BEFORE_SIGNING_APPROVAL, SIGNING_APPROVAL_DAY, AFTER_SIGNING_APPROVAL_DAY_ANOMALY, RELISTED_GAP_VIEWING }
    public record Result(long listingId,long listingVersion,long occurredMs,Disposition disposition){}
    private record Current(String status,Long version,boolean hasHold,String signingStatus){}
}
