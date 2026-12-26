package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 本域原店准入与同案准备共用事务锁。即使没有活跃资料，也不能在跨库生效窗漏掉新增。 */
public final class CustomerHrCaseAdmission {
    private record Hold(long store,UUID ref,long version,String target,String receipt) { }
    private final JdbcTemplate jdbc; private final long company;
    private final HrHandoffEffectiveVisibilityRpc release; private final Pin market;
    private final String keyId; private final PrivateKey key; private final Clock clock;
    private CustomerHrPartialPreparation partial;
    void bindPartial(CustomerHrPartialPreparation value){if(partial!=null)throw reject();partial=Objects.requireNonNull(value);}
    void requireOldOutgoingAvailable(Target t){
        start(t);for(var old:holding(t.source().outgoing(),t.originalStore()))clear(t.source().outgoing(),old);
    }
    CustomerHrCaseAdmission(JdbcTemplate jdbc,long company,HrHandoffEffectiveVisibilityRpc release,Pin market,String keyId,PrivateKey key,Clock clock){
        this.jdbc=jdbc;this.company=company;this.release=release;this.market=market;this.keyId=keyId;this.key=key;this.clock=clock;
    }
    public void lockSignedActor(){lock(AuthzRequestScope.actorId());}
    public void allowProfile(){
        var c=AuthzRequestScope.requireCurrent().context();
        if(!Long.valueOf(company).equals(c.companyId()))throw reject();
        allow(AuthzRequestScope.actorId(),c.orgStoreId());
    }
    public void allowInquiry(long profile) {
        var c=AuthzRequestScope.requireCurrent().context(); long actor=AuthzRequestScope.actorId();
        if(!Long.valueOf(company).equals(c.companyId()))throw reject();
        // 仅对真实原签入且仍同一经办人的原档确定所属；不能用经纪人当前门店代替客户归属。
        var homes=jdbc.queryForList("""
             SELECT o.store_org_id FROM customer_profile p JOIN customer_profile_original_store o ON o.profile_id=p.id
             JOIN customer_hr_creation_coverage a ON a.item_kind='PROFILE' AND a.resource_id=p.id AND a.profile_id=p.id
               AND a.company_id=o.company_id AND a.original_store_id=o.store_org_id AND a.operation_actor_id=o.initial_owner_user_id
               AND a.asset_owner_at_create=o.initial_owner_user_id AND a.source_primary_digest=o.ingress_binding_sha256
               AND a.source_secondary_digest=o.signed_scope_sha256
             WHERE p.id=? AND p.deleted=0 AND o.company_id=? AND p.owner_user_id=? AND o.initial_owner_user_id=?
               AND p.broker_id=o.initial_broker_id LIMIT 2
             """,Long.class,profile,company,actor,actor);
        Long nativeStore=homes.size()==1&&Objects.equals(homes.get(0),c.orgStoreId())?homes.get(0):null;
        allow(actor,nativeStore);
    }
    void allowProject(long previous,long next,long actualCompany,long store){
        if(actualCompany!=company||store<1)throw reject();
        lock(Math.min(previous,next));lock(Math.max(previous,next));
        allow(previous,store);
        if(next!=previous)allow(next,store);
    }
    void start(Target t) {
        if(t.source().company()!=company)throw reject();
        lock(Math.min(t.source().outgoing(),t.source().receiver()));
        lock(Math.max(t.source().outgoing(),t.source().receiver()));
        if(partial!=null)partial.allowIncomingHandoff(t.source().outgoing(),t.originalStore());
    }
    void checkReceiver(Target t){
        // 接手人不能在另一仍有效的出库窗口收到本次项目后被漏交。
        allow(t.source().receiver(),t.originalStore());
    }
    void hold(Target t,String prepared) {
        start(t);long actor=t.source().outgoing();
        if(partial!=null)partial.allowScope(actor,t.originalStore());
        var exact=new Hold(t.originalStore(),t.source().caseRef(),t.version(),t.binding(),prepared);
        var old=holding(actor,t.originalStore());
        if(old.equals(List.of(exact)))return;
        for(var former:old)clear(actor,former);
        if(jdbc.update("""
             INSERT INTO customer_hr_scope_reservation(actor_id,original_store,case_ref,version_no)
             VALUES(?,?,?,?)
             """,actor,exact.store(),exact.ref().toString(),exact.version())!=1)throw reject();
    }
    void require(Target t,String prepared) {
        start(t);
        if(!holding(t.source().outgoing(),t.originalStore()).equals(List.of(new Hold(t.originalStore(),t.source().caseRef(),t.version(),t.binding(),prepared))))
            throw reject();
    }
    private void allow(long actor,Long store) {
        lock(actor);
        if(partial!=null)partial.allowScope(actor,store);
        var held=holding(actor,store);
        if(held.size()>16)throw reject();
        for(var one:held)clear(actor,one);
    }
    private void lock(long actor) {
        if(actor<1||!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw reject();
        jdbc.update("INSERT INTO customer_hr_scope_actor(actor_id) VALUES(?) ON DUPLICATE KEY UPDATE actor_id=actor_id",actor);
        if(!jdbc.queryForList("SELECT actor_id FROM customer_hr_scope_actor WHERE actor_id=? FOR UPDATE",Long.class,actor).equals(List.of(actor)))throw reject();
    }
    private List<Hold> holding(long actor,Long store) {
        return jdbc.query("""
            SELECT r.original_store,r.case_ref,r.version_no,p.target_digest,p.receipt_id
              FROM customer_hr_scope_reservation r JOIN customer_hr_case_prepared p ON p.case_ref=r.case_ref AND p.version_no=r.version_no
             WHERE r.actor_id=? AND (? IS NULL OR r.original_store=?) ORDER BY r.original_store LIMIT 17 FOR UPDATE
             """,(r,n)->new Hold(r.getLong(1),UUID.fromString(r.getString(2)),r.getLong(3),r.getString(4),r.getString(5)),actor,store,store);
    }
    private void clear(long actor,Hold h) {
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,Domain.CUSTOMER,
                    h.ref(),h.version(),h.target(),h.receipt(),clock.instant(),keyId,key);
        var signed=release.check(q);if(signed==null)throw reject();signed.verify(q,market,clock.instant());
        if(jdbc.update("""
              DELETE FROM customer_hr_scope_reservation WHERE actor_id=? AND original_store=? AND case_ref=? AND version_no=?
              """,actor,h.store(),h.ref().toString(),h.version())!=1)throw reject();
    }
    private static AuthzException reject(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
