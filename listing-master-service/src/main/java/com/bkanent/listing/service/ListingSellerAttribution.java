package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.customer.CustomerProfileVerifyClient.FormalOwnerEvidence;
import com.bkanent.listing.entity.ListingEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.util.Objects;

/** 首次正式归属只追加当前真核实事实；物理房ID唯一键与原历史共同防止重复计入。 */
public final class ListingSellerAttribution {
    private ListingSellerAttribution(){}
    public static long company() {
        Long c=AuthzRequestScope.requireCurrent().context().companyId();
        if(c==null||c<=0) throw new RagException(RagErrorCode.FORBIDDEN,"company");
        return c;
    }
    public static void requireLive(String operation,FormalOwnerEvidence proof) {
        AuthzRequestScope.requireOperation(operation);
        if(proof==null || proof.expiresAt()<=Instant.now().getEpochSecond()) throw ListingDelistConflict.OWNER_VERIFICATION_EXPIRED.failure();
    }
    private static long store() {
        Long s=AuthzRequestScope.requireCurrent().context().orgStoreId();
        if(s==null||s<=0) throw new RagException(RagErrorCode.FORBIDDEN,"store");
        return s;
    }
    public static void fillFirst(ListingEntity row, FormalOwnerEvidence proof,String hash,Long attributedStore) {
        if(proof.attestationRef()==null) return;
        if(row.getPhysicalIdentityKey()==null || row.getSellerFirstActor()!=null) throw ListingDelistConflict.PHYSICAL_IDENTITY_CONFLICT.failure();
        row.setSellerFirstActor(AuthzRequestScope.actorId());row.setSellerFirstBroker(AuthzRequestScope.requireBrokerIdentity());
        row.setSellerFirstCompany(company());
        // 已启用原申请自然日真源则使用其确证归属；未启用时只接受真实签名现店，不猜未知。
        row.setSellerFirstStore(attributedStore==null?store():attributedStore);
        row.setSellerFirstOwnerSourceId(row.getOwnerCustomerId());
        row.setSellerFirstAttestationRef(proof.attestationRef());row.setSellerFirstSourceRevision(proof.sourceIdentityRevision());row.setSellerFirstBoundMs(System.currentTimeMillis());row.setSellerFirstCommandHash(hash);
    }
    public static void appendFirst(JdbcTemplate jdbc,long listing,long version,String key,long source,
                                   FormalOwnerEvidence proof,String hash) {
        if(proof.attestationRef()==null) return;
        // 同一挂牌原物理键、当前原业主和版号已锁。已确认的唯一首次事实永不覆盖。
        int changed=jdbc.update("""
            UPDATE listing_info SET seller_first_actor=?,seller_first_broker=?,seller_first_company=?,seller_first_store=?,
                seller_first_owner_source_id=?,seller_first_attestation_ref=?,seller_first_source_revision=?,seller_first_bound_ms=?,seller_first_command_hash=?,
                updated_at=updated_at
            WHERE id=? AND version=? AND physical_identity_key=? AND owner_customer_id=? AND deleted=0 AND seller_first_actor IS NULL
            """,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),company(),store(),source,proof.attestationRef(),proof.sourceIdentityRevision(),
                System.currentTimeMillis(),hash,listing,version,key,source);
        if(changed!=1) throw ListingDelistConflict.PHYSICAL_IDENTITY_CONFLICT.failure();
    }
}
