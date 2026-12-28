package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.listing.entity.ListingStatusRecordEntity;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.mapper.ListingStatusRecordMapper;
import com.bkanent.listing.rag.ListingRagOutbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.Objects;
import java.util.UUID;

/** 双人正式作废的唯一状态效果：原成交不改，释放原主位，回到原真实性复挂牌入口。 */
@Service
public final class ListingTransferVoidEffect {
    private final JdbcTemplate jdbc;
    private final ListingMapper listings;
    private final ListingStatusRecordMapper history;
    private final ListingRagOutbox outbox;
    public ListingTransferVoidEffect(JdbcTemplate jdbc,ListingMapper listings,ListingStatusRecordMapper history,ListingRagOutbox outbox){
        this.jdbc=jdbc;this.listings=listings;this.history=history;this.outbox=outbox;
    }
    void lock(long listing){outbox.lock(listing);}
    boolean eligible(long listing,UUID signing,UUID completion){
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_transfer_completion c JOIN listing_signing_registration r
              ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id AND r.status='APPROVED' AND r.registration_revision=c.signing_revision
            JOIN listing_signing_primary_hold h ON h.listing_id=c.listing_id AND h.hold_id=c.hold_id AND h.signing_id=c.signing_id
            JOIN listing_info l ON l.id=c.listing_id AND l.deleted=0 AND l.status IN ('ON_SALE','SOLD')
            WHERE c.listing_id=? AND c.signing_id=? AND c.completion_id=? AND l.version>=0 AND l.version<9223372036854775807)
            """,Boolean.class,listing,signing.toString(),completion.toString()));
    }
    void apply(long listing,UUID signing,UUID completion,UUID confirmation,long actor,long now){
        var source=jdbc.query("""
            SELECT c.approval_id,c.hold_id,c.signing_revision,r.actor_user_id,s.actor_user_id
            FROM listing_transfer_completion c JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id
            JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.signing_id=c.signing_id
            JOIN listing_signing_primary_hold h ON h.listing_id=c.listing_id AND h.hold_id=c.hold_id AND h.signing_id=c.signing_id
            WHERE c.completion_id=? AND c.listing_id=? AND c.signing_id=? AND r.status='APPROVED' AND r.registration_revision=c.signing_revision
            """,(r,n)->new Source(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5)),
            completion.toString(),listing,signing.toString());
        if(source.size()!=1)throw conflict();
        var s=source.get(0);
        if(s.revision()<=0||s.revision()==Long.MAX_VALUE||actor==s.reporter()||actor==s.submitter())throw conflict();
        var current=listings.selectById(listing);
        if(current==null||current.getVersion()==null||current.getVersion()==Long.MAX_VALUE
                ||!("ON_SALE".equals(current.getStatus())||"SOLD".equals(current.getStatus())))throw conflict();
        long oldVersion=current.getVersion();
        if(jdbc.update("""
            UPDATE listing_signing_registration SET status='CANCELLED',registration_revision=?
            WHERE signing_id=? AND initial_hold_id=? AND registration_revision=? AND status='APPROVED'
            """,s.revision()+1,signing.toString(),s.hold(),s.revision())!=1)throw conflict();
        if(jdbc.update("DELETE FROM listing_signing_primary_hold WHERE listing_id=? AND signing_id=? AND hold_id=?",listing,signing.toString(),s.hold())!=1)throw conflict();
        if(jdbc.update("UPDATE listing_info SET status='OFFLINE',version=version+1 WHERE id=? AND deleted=0 AND status=? AND version=?",
                listing,current.getStatus(),oldVersion)!=1)throw conflict();
        var record=new ListingStatusRecordEntity();
        record.setListingId(listing);record.setFromStatus(current.getStatus());record.setToStatus("OFFLINE");
        record.setAction("TRANSFER_VOID_OFFLINE");record.setReason("原成交经独立审核作废，重新挂牌须真实性审核");
        record.setOperatorUserId(actor);record.setRequestId(confirmation.toString());
        if(history.insert(record)!=1||record.getId()==null)throw conflict();
        var price=current.getAskingPriceYuan()!=null?current.getAskingPriceYuan():
                current.getTotalPrice()==null?null:current.getTotalPrice().movePointRight(4);
        jdbc.update("""
            INSERT INTO listing_delist_snapshot(delist_record_id,listing_id,listing_version,owner_customer_id,title,address,layout,area,asking_price_yuan)
            VALUES(?,?,?,?,?,?,?,?,?)
            """,record.getId(),listing,oldVersion,current.getOwnerCustomerId(),current.getTitle(),current.getAddress(),current.getLayout(),current.getArea(),price);
        current.setStatus("OFFLINE");current.setVersion(oldVersion+1);
        var event=outbox.publishLocked(listing,current);
        jdbc.update("""
            INSERT INTO listing_transfer_void_effect(confirmation_id,completion_id,listing_id,signing_id,approval_id,released_hold_id,
              revision_before,revision_after,listing_version_before,listing_version_after,status_record_id,index_event_id,effected_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,confirmation.toString(),completion.toString(),listing,signing.toString(),s.approval(),s.hold(),s.revision(),s.revision()+1,
            oldVersion,oldVersion+1,record.getId(),event.eventId(),now);
        emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.TRANSFER_VOIDED,signing.toString(),confirmation.toString(),now);
        // 已封存候补及原通知是历史证据，作废不重新打开旧周期、不触发递补。
    }
    private record Source(String approval,String hold,long revision,long reporter,long submitter){}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private ListingSalesEventOutbox salesEvents;
    @org.springframework.beans.factory.annotation.Autowired
    void bindSalesEvents(ListingSalesEventOutbox value){salesEvents=value;}
    private void emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind kind,String signing,String fact,long recorded){
        if(salesEvents!=null)salesEvents.append(kind,signing,fact,recorded);
    }
}
