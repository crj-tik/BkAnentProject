package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingOwnSigningHistoryService {
    private static final String OWN = """
            FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
            WHERE d.listing_id=? AND r.actor_user_id=? AND d.actor_user_id=? AND d.broker_id=?
            """;

    private static final String HANDOFF_OWN="""
            FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
            JOIN listing_hr_unsigned_signing_submission b ON
            """+ListingHrUnsignedSigning.MATCH_LINEAGE+"""
            WHERE d.listing_id=? AND b.actual_actor=? AND b.actual_broker=? AND b.company_id=? AND b.original_store=?
            """;
    private ListingHrUnsignedSigning hrUnsigned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrUnsignedSigning(ListingHrUnsignedSigning actual){hrUnsigned=actual;}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ListingSigningCurrentVersionService versions;
    private final ListingTransferEvidenceService transfer;

    public ListingOwnSigningHistoryService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            ListingSigningCurrentVersionService versions, ListingTransferEvidenceService transfer) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.versions = versions;
        this.transfer = transfer;
    }

    public Page page(long listingId, UUID after, int limit) {
        AuthzRequestScope.requireOperation(ListingSigningRegistrationService.WRITE);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        if (listingId <= 0 || limit < 1 || limit > 50) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return Objects.requireNonNull(transaction.execute(tx -> {
            var owner = versions.lockListing(listingId);
            boolean ordinary=owner.user()!=null?owner.user().equals(actor):Objects.equals(owner.broker(),broker);
            if(!ordinary&&hrUnsigned==null)throw denied();
            boolean transferAuthorized=AuthzRequestScope.hasOperation(ListingTransferEvidenceService.OPERATION);
            String filter=ordinary?OWN:HANDOFF_OWN;
            var args=new ArrayList<Object>(ordinary?List.of(listingId,actor,actor,broker):List.of(listingId,actor,broker,
                     identity("COMPANY"),identity("ORG_STORE")));
            if(!ordinary){
                var bound=jdbc.queryForList("SELECT r.signing_id "+filter+" LIMIT 1",String.class,args.toArray());
                if(bound.size()!=1||hrUnsigned.active(listingId,UUID.fromString(bound.get(0)),actor,broker)==null)throw denied();
            }
            String seek="";
            if (after != null) {
                var anchorArgs=new ArrayList<>(args);anchorArgs.add(after.toString());
                var anchors=jdbc.query("SELECT r.registered_ms "+filter+" AND r.signing_id=?",(rs,n)->rs.getLong(1),anchorArgs.toArray());
                if (anchors.size() != 1) throw denied();
                long registered = anchors.get(0);
                seek = " AND (r.registered_ms<? OR (r.registered_ms=? AND r.signing_id<?))";
                args.addAll(List.of(registered, registered, after.toString()));
            }
            args.add(limit + 1);
            var rows = jdbc.query("""
                    SELECT r.signing_id,r.status,r.registration_revision,d.seller_profile_id
                    """+filter+seek+" ORDER BY r.registered_ms DESC,r.signing_id DESC LIMIT ?",
                    (rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)), args.toArray());
            var items = rows.stream().limit(limit).map(row -> {
                String progress=null;
                if(transferAuthorized&&Objects.equals(owner.seller(),row.seller())){
                    if("APPROVED".equals(row.status())&&"ON_SALE".equals(owner.status()))progress=transfer.progressUnderListingLock(listingId,row.signingId());
                    else {
                        // 已结束的原交易只投影真实过户终止或独立作废，不把普通签约取消伪装成过户。
                        progress=jdbc.queryForObject("""
                            SELECT CASE WHEN EXISTS(SELECT 1 FROM listing_transfer_void_effect e JOIN listing_transfer_void_confirmation f
                              ON f.confirmation_id=e.confirmation_id AND f.completion_id=e.completion_id
                              WHERE e.listing_id=? AND e.signing_id=?) THEN 'VOIDED'
                              WHEN EXISTS(SELECT 1 FROM listing_transfer_termination t WHERE t.listing_id=? AND t.signing_id=?) THEN 'TERMINATED'
                              WHEN EXISTS(SELECT 1 FROM listing_transfer_completion c WHERE c.listing_id=? AND c.signing_id=?) THEN 'CONFIRMED' ELSE NULL END
                            """,String.class,listingId,row.signingId(),listingId,row.signingId(),listingId,row.signingId());
                    }
                }
                return new Item(listingId, row.signingId(), row.status(), row.revision(), progress);
            }).toList();
            AuthzRequestScope.requireOperation(ListingSigningRegistrationService.WRITE);
            if (transferAuthorized) AuthzRequestScope.requireOperation(ListingTransferEvidenceService.OPERATION);
            return new Page(items, rows.size() > limit ? items.get(items.size() - 1).signingId() : null);
        }));
    }

    private static long identity(String key){var v=AuthzRequestScope.businessIdentity(key);if(v==null||v<1)throw denied();return v;}
    private static AuthzException denied() {
        return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    public record Page(List<Item> items, String nextAfter) {}
    public record Item(long listingId, String signingId, String signingStatus, long registrationRevision, String transferProgress) {}
    private record Row(String signingId, String status, long revision, long seller) {}
}
