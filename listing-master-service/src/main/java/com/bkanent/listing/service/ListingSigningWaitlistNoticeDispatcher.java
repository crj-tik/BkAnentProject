package com.bkanent.listing.service;

import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.List;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import static com.bkanent.common.rpc.AuthorizedNotificationPermit.*;

/** 递补和封存已落库之后独立投站内；无回执保留原通知键。 */
@Component
@ConditionalOnProperty(name={ListingSigningWaitlist.SWITCH,"listing.signing-waitlist.station-notice-enabled"},havingValue="true")
class ListingSigningWaitlistNoticeDispatcher {
    private final JdbcTemplate jdbc;
    private final ListingSigningWaitlist waitlist;
    private final Clock clock=Clock.systemUTC();
    private final String keyId;
    private final PrivateKey key;
    private String cursor="";
    private static final Logger LOG=LoggerFactory.getLogger(ListingSigningWaitlistNoticeDispatcher.class);
    @DubboReference(check=false,init=false,timeout=2500,retries=0,parameters={"serialization=fastjson2"})
    private NotificationRpcService notifications;
    ListingSigningWaitlistNoticeDispatcher(JdbcTemplate jdbc,ListingSigningWaitlist waitlist,Environment env){
        this.jdbc=jdbc;this.waitlist=waitlist;
        keyId=env.getRequiredProperty("listing.appointment-cancellation-inbox.key-id");
        key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty("listing.appointment-cancellation-inbox.private-key-file")));
    }
    private record Event(String id,String waitlist,long listing,String type,long actor,String source,long at){}
    @Scheduled(fixedDelayString="${listing.signing-waitlist.notice-interval-ms:30000}")
    synchronized void send(){
        List<Event> rows=jdbc.query("""
             SELECT n.notice_key,n.waitlist_id,n.listing_id,n.event_type,n.recipient_id,n.event_id,n.event_ms
              FROM listing_signing_waitlist_notice n JOIN listing_signing_waitlist_entry e ON e.waitlist_id=n.waitlist_id AND e.listing_id=n.listing_id
              JOIN listing_signing_waitlist_cycle c ON c.listing_id=e.listing_id AND c.sale_review_id=e.sale_review_id
             WHERE n.notice_receipt IS NULL AND n.notice_key>?
                AND ((n.event_type='PROMOTED' AND e.stage='RESERVED' AND e.expires_ms>? AND n.event_id=e.promotion_id AND n.event_ms=e.promoted_ms)
                  OR (n.event_type='COMPLETED' AND e.stage='SEALED' AND n.event_id=c.completion_id))
             ORDER BY n.notice_key LIMIT 12
            """,(r,i)->new Event(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getLong(5),r.getString(6),r.getLong(7)),cursor,clock.millis());
        cursor=rows.size()<12?"":rows.get(rows.size()-1).id();
        for(var event:rows){
            try {
                if(!waitlist.noticeRecipient(event.listing(),ListingSigningWaitlist.uuid(event.waitlist()),event.actor()))continue;
                boolean promoted=event.type().equals("PROMOTED");
                String scene=promoted?SIGNING_WAITLIST_PROMOTED_SCENE:SIGNING_WAITLIST_COMPLETED_SCENE;
                String title=promoted?SIGNING_WAITLIST_PROMOTED_TITLE:SIGNING_WAITLIST_COMPLETED_TITLE;
                String body=promoted?SIGNING_WAITLIST_PROMOTED_CONTENT:SIGNING_WAITLIST_COMPLETED_CONTENT;
                long now=clock.instant().getEpochSecond();
                var permit=AuthorizedNotificationPermitSignature.sign(new AuthorizedNotificationPermit("listing-master-service",keyId,
                    SIGNING_WAITLIST_OPERATION,event.actor(),scene,title,body,event.id(),now,now+30,
                    AuthorizedNotificationPermitSignature.payloadHash(scene,title,body),null),key);
                var receipt=notifications.sendAuthorizedListingSigningWaitlist(permit);
                if(receipt!=null&&receipt>0)jdbc.update("""
                    UPDATE listing_signing_waitlist_notice SET notice_receipt=?
                    WHERE notice_key=? AND waitlist_id=? AND listing_id=? AND event_type=? AND event_id=? AND recipient_id=?
                      AND event_ms=? AND notice_receipt IS NULL
                    """,receipt,event.id(),event.waitlist(),event.listing(),event.type(),event.source(),event.actor(),event.at());
            }catch(RuntimeException noReceipt){
                LOG.debug("候补站内通知尚无原键回执：{}",noReceipt.getClass().getSimpleName());
            }
        }
    }
}
