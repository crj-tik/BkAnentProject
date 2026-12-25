package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rpc.ListingInquiryVerifyResponse;
import com.bkanent.customer.entity.CustomerListingInquiryEntity;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 本人真实项目首次咨询归属：先记录原业务，再按实际有效的核验结果确认唯一首位。 */
@Component
public final class BuyerProjectAttributionStore {
    public static final String HISTORICAL="HISTORICAL_UNCONFIRMED";
    public static final String PENDING="PENDING_VERIFICATION";
    public static final String FIRST="FIRST_CONFIRMED";
    public static final String NOT_FIRST="NOT_FIRST";
    public static final String UNVERIFIED="UNVERIFIED_BUYER";
    public static final String PROJECT_UNKNOWN="PROJECT_UNCONFIRMED";
    public static final String INELIGIBLE="NOT_ELIGIBLE";
    private final JdbcTemplate jdbc;
    private final CustomerIdentityAttestationService identities;

    public BuyerProjectAttributionStore(JdbcTemplate jdbc,CustomerIdentityAttestationService identities) {
        this.jdbc=jdbc;this.identities=identities;
    }

    private void requireTransaction() {
        if(!TransactionSynchronizationManager.isActualTransactionActive()
               ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))
            throw new IllegalStateException("买方项目归属必须与当前本域原业务事实同事务");
    }

    public String status(long inquiry,boolean originalReceipt) {
        String column=originalReceipt?"initial_state":"attribution_state";
        var states=jdbc.queryForList("SELECT "+column+" FROM customer_buyer_project_inquiry WHERE inquiry_id=?",String.class,inquiry);
        if(states.size()>1)throw new IllegalStateException("同一原咨询存在多个归属记录");
        return states.isEmpty()?HISTORICAL:states.get(0);
    }

    public void recordOriginal(CustomerListingInquiryEntity row,boolean ownsOriginalSource,boolean hasDayStore,
                               ListingInquiryVerifyResponse verified,byte[] commandHash) {
        requireTransaction();
        String state=INELIGIBLE;
        CustomerIdentityAttestationService.BuyerProjectSourceEvidence buyer=null;
        Long company=AuthzRequestScope.requireCurrent().context().companyId();
        Long store=null;
        var project=verified.project();
        if(ownsOriginalSource&&AuthzRequestScope.hasOperation("customer.inquiry.write.own")&&company!=null&&company>0) {
            if(project==null)state=PROJECT_UNKNOWN;
            else {
                AuthzRequestScope.requireOperation("customer.inquiry.write.own");
                // 普通咨询合法性仍由原入口负责，额外核证不足不得冒称首次。
                boolean sourceAvailable=true;
                try {buyer=identities.currentOwnBuyerProjectSourceEvidence(row.getCustomerId(),company);}
                catch(AuthzException ex) {
                    if(ex.code()!=AuthzErrorCode.PERMISSION_DENIED&&ex.code()!=AuthzErrorCode.AUTHORIZATION_UNAVAILABLE
                            &&ex.code()!=AuthzErrorCode.CONTEXT_CONFLICT)throw ex;
                    sourceAvailable=false;
                }
                if(buyer==null)state=sourceAvailable?UNVERIFIED:INELIGIBLE;
                else {
                    if(hasDayStore) {
                        var actual=jdbc.queryForList("""
                            SELECT attributed_store_org_id FROM customer_inquiry_day_store_origin
                            WHERE inquiry_id=? AND company_id=? AND actor_user_id=? AND broker_id=? AND listing_id=?
                                AND listing_version=? AND command_digest=?
                            """,Long.class,row.getId(),company,row.getOwnerUserId(),row.getBrokerId(),row.getListingId(),
                                row.getCheckedListingVersion(),HexFormat.of().formatHex(commandHash));
                        if(actual.size()!=1)throw new IllegalStateException("原咨询门店证据缺失");
                        store=actual.get(0);
                    } else store=AuthzRequestScope.requireCurrent().context().orgStoreId();
                    if(store!=null&&store>0)state=PENDING;
                }
            }
        }
        if(PENDING.equals(state))requireLiveProject(verified);
        // 只存原真实证明摘要，不保存签名短票、凭证、原私人证件号码。
        jdbc.update("""
            INSERT INTO customer_buyer_project_inquiry(inquiry_id,initial_state,attribution_state,person_id,project_key,address_guard_key,
                source_profile_id,source_revision,attestation_id,actor_user_id,broker_id,company_id,attributed_store,listing_id,
                listing_version,command_hash,initial_project_proof)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,row.getId(),state,state,buyer==null?null:buyer.personId(),project==null?null:project.projectKey(),
            project==null?null:project.addressGuardKey(),row.getCustomerId(),buyer==null?null:buyer.identityRevision(),
            buyer==null?null:buyer.attestationRef(),row.getOwnerUserId(),row.getBrokerId(),company,store,row.getListingId(),
            verified.listingVersion(),HexFormat.of().formatHex(commandHash),project==null?null:verified.projectProof().requestHash());
        if(PENDING.equals(state))requireLiveProject(verified);
    }

    static void requireLiveProject(ListingInquiryVerifyResponse result) {
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
        if(result.project()==null||result.projectProof()==null||
                result.projectProof().expiresAtEpochSecond()<=Instant.now().getEpochSecond())
            throw new AuthzException(AuthzErrorCode.EXPIRED);
    }

    private record Candidate(long inquiry,String person,String project,String guard,long source,long revision,String attestation,
                             long actor,long broker,long company,long store,long listing,String state) {}

    boolean lockCurrentSource(long source,Long actor,Long broker) {
        if(actor==null||broker==null||!AuthzRequestScope.present()||AuthzRequestScope.actorId()!=actor
                ||AuthzRequestScope.requireBrokerIdentity()!=broker)return false;
        // 与已存在本人确认和HR锁一致，先源档后原咨询。
        return jdbc.query("SELECT id FROM customer_profile WHERE id=? AND owner_user_id=? AND broker_id=? AND profile_type='CUSTOMER' AND deleted=0 FOR UPDATE",
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>)r->r.next(),source,actor,broker);
    }

    /** 已有原咨询被实际重新确认为有效时才竞争同一人员与项目的唯一首位。调用方持原记录/确认代次锁。 */
    void confirmEffective(long inquiry,long source,long actor,long broker,ListingInquiryVerifyResponse verified) {
        requireTransaction();
        var rows=jdbc.query("""
            SELECT inquiry_id,person_id,project_key,address_guard_key,source_profile_id,source_revision,attestation_id,
                actor_user_id,broker_id,company_id,attributed_store,listing_id,attribution_state
            FROM customer_buyer_project_inquiry WHERE inquiry_id=? AND attribution_state='PENDING_VERIFICATION' FOR UPDATE
            """,(r,n)->new Candidate(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),
                r.getString(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getLong(12),r.getString(13)),inquiry);
        if(rows.isEmpty())return; // 历史、普通或已经结论，不反查补造首位。
        if(rows.size()!=1)throw new IllegalStateException("原项目归属记录重复");
        var c=rows.get(0);
        if(c.actor()!=actor||c.broker()!=broker||c.source()!=source||!AuthzRequestScope.present()
                ||AuthzRequestScope.actorId()!=actor||AuthzRequestScope.requireBrokerIdentity()!=broker
                ||!Long.valueOf(c.company()).equals(AuthzRequestScope.requireCurrent().context().companyId()))return;
        if(!ListingInquiryVerifyResponse.ACCESSIBLE.equals(verified.result())||!"ON_SALE".equals(verified.status())
                ||!Long.valueOf(c.listing()).equals(verified.listingId()))return;
        var project=verified.project();
        if(project==null||!c.project().equals(project.projectKey())||!c.guard().equals(project.addressGuardKey())) {
            setState(c.inquiry(),PROJECT_UNKNOWN,null,null,null);
            return;
        }
        requireLiveProject(verified);
        var buyer=identities.currentOwnBuyerProjectSourceEvidence(c.source(),c.company());
        if(buyer==null||!c.person().equals(buyer.personId())||!c.attestation().equals(buyer.attestationRef())
                ||c.revision()!=buyer.identityRevision()||!identities.lockCurrentProjectCanonical(buyer)){
            setState(c.inquiry(),INELIGIBLE,null,null,null);
            return;
        }
        long effective=System.currentTimeMillis();
        String proof=verified.projectProof().requestHash();
        // 数据库两项唯一约束串行化真实已确认项目：同址不同项目名不能另造首次，已存在首位不覆盖。
        jdbc.update("""
            INSERT INTO customer_buyer_project_relationship(person_id,project_key,address_guard_key,first_inquiry_id,
                first_source_profile_id,first_source_revision,first_attestation_id,first_actor,first_broker,first_company,first_store,
                first_listing_id,first_listing_version,first_project_proof,first_effective_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON DUPLICATE KEY UPDATE project_key=project_key
            """,c.person(),c.project(),c.guard(),c.inquiry(),c.source(),c.revision(),c.attestation(),c.actor(),c.broker(),
                c.company(),c.store(),c.listing(),verified.listingVersion(),proof,effective);
        record First(String project,long inquiry) {}
        var first=jdbc.query("""
            SELECT project_key,first_inquiry_id FROM customer_buyer_project_relationship
            WHERE person_id=? AND address_guard_key=? FOR UPDATE
            """,(r,n)->new First(r.getString(1),r.getLong(2)),c.person(),c.guard());
        if(first.size()!=1)throw new IllegalStateException("真实项目唯一事实无法核对");
        var original=first.get(0);
        String state=!c.project().equals(original.project())?PROJECT_UNKNOWN:original.inquiry()==inquiry?FIRST:NOT_FIRST;
        setState(inquiry,state,verified.listingVersion(),proof,effective);
        requireLiveProject(verified);
    }

    /** 原本人真实项目咨询复用。未证实项目、身份或现业务不能作为签约前置。 */
    public Long reuseOwnProjectInquiry(long source,ListingInquiryVerifyResponse target) {
        requireTransaction();
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
        long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        Long company=AuthzRequestScope.requireCurrent().context().companyId();
        if(company==null||!lockCurrentSource(source,actor,broker)||target.project()==null)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireLiveProject(target);
        var buyer=identities.currentOwnBuyerProjectSourceEvidence(source,company);
        if(buyer==null||!identities.lockCurrentProjectCanonical(buyer))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var ids=jdbc.queryForList("""
            SELECT q.id FROM customer_buyer_project_inquiry c JOIN customer_listing_inquiry q ON q.id=c.inquiry_id
            WHERE c.source_profile_id=? AND c.person_id=? AND c.project_key=? AND c.address_guard_key=?
                AND c.source_revision=? AND c.attestation_id=? AND c.company_id=? AND q.customer_id=c.source_profile_id
                AND q.owner_user_id=? AND q.broker_id=? AND q.deleted=0 AND q.status<>'CLOSED'
                AND ((q.validation_state='CONFIRMED' AND c.attribution_state IN('FIRST_CONFIRMED','NOT_FIRST'))
                   OR (q.validation_state IN('CONFIRMED','NEEDS_RECHECK') AND c.attribution_state='PENDING_VERIFICATION'))
            ORDER BY CASE WHEN c.attribution_state IN('FIRST_CONFIRMED','NOT_FIRST') THEN 0 ELSE 1 END,q.id LIMIT 1 FOR UPDATE
            """,Long.class,source,buyer.personId(),target.project().projectKey(),target.project().addressGuardKey(),
                buyer.identityRevision(),buyer.attestationRef(),company,actor,broker);
        requireLiveProject(target);
        return ids.isEmpty()?null:ids.get(0);
    }

    /** 仅供原已核实签约资格调用：原买方的实际已生效咨询，不以第一经纪身份代替现有权限。 */
    public Long qualifyingInquiry(long source,long actor,long broker,long company,
                           com.bkanent.common.rpc.ListingProjectEvidence project,long sourceRevision,String proof) {
        if(project==null||source<=0||actor<=0||broker<=0||company<=0||proof==null)return null;
        var ids=jdbc.queryForList("""
            SELECT q.id FROM customer_buyer_project_inquiry c JOIN customer_listing_inquiry q ON q.id=c.inquiry_id
            WHERE c.source_profile_id=? AND c.project_key=? AND c.address_guard_key=?
                AND c.source_revision=? AND c.attestation_id=? AND c.company_id=? AND q.customer_id=c.source_profile_id
                AND q.owner_user_id=? AND q.broker_id=? AND q.deleted=0 AND q.status<>'CLOSED'
                AND q.validation_state='CONFIRMED' AND c.attribution_state IN('FIRST_CONFIRMED','NOT_FIRST')
                AND c.final_listing_version IS NOT NULL AND c.final_project_proof IS NOT NULL
            ORDER BY q.id LIMIT 1
            """,Long.class,source,project.projectKey(),project.addressGuardKey(),sourceRevision,proof,company,actor,broker);
        return ids.isEmpty()?null:ids.get(0);
    }

    private void setState(long inquiry,String state,String version,String proof,Long effective) {
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
        if(jdbc.update("""
            UPDATE customer_buyer_project_inquiry SET attribution_state=?,final_listing_version=?,final_project_proof=?,effective_ms=?
            WHERE inquiry_id=? AND attribution_state='PENDING_VERIFICATION'
            """,state,version,proof,effective,inquiry)!=1)throw new IllegalStateException("原咨询归属状态已变化");
    }
}
