package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只核已走原业务授权和普通关闭路径的终态，不能令旧项或代理闭项自动变真。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name=CustomerHrLifecycleCoverage.SWITCH,havingValue="true")
public final class CustomerHrLifecycleCoverage {
    public static final String SWITCH="handoff.hr-rehearsal.customer-lifecycle-enabled";
    private final JdbcTemplate jdbc;
    public CustomerHrLifecycleCoverage(JdbcTemplate jdbc,Environment env) {
        if (!"127.0.0.1".equals(env.getProperty("server.address"))) throw new IllegalStateException("仅允许隔离回环的客户生命周期取证");
        this.jdbc=Objects.requireNonNull(jdbc);
    }
    public void profileDeleted(long profile) {
        register("PROFILE",profile,"DELETE","/customers/"+profile,"customer.delete.own",null);
    }
    public void inquiryClosed(long inquiry,String from) {
        if ("OPEN".equals(from) || "FOLLOWING".equals(from))
            register("INQUIRY",inquiry,"PUT","/customers/inquiries/"+inquiry+"/status","customer.inquiry.write.own",from);
    }
    private void register(String kind,long resource,String method,String path,String operation,String from) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) throw conflict();
        var auth=AuthzRequestScope.requireCurrent();
        var actor=AuthzRequestScope.actorId(); var company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        var broker=AuthzRequestScope.businessIdentity("BROKER"); var store=auth.context().orgStoreId();
        if (company==null || company<=0 || broker==null || broker<=0 || store==null || store<=0
                || auth.snapshot().businessAdmin() || !AuthzRequestScope.hasOperation(operation)) return;
        final RequestBinding bind;
        try { bind=AuthzRequestScope.requireOriginalIngress().binding(); }
        catch (AuthzException absent) { if (absent.code()==AuthzErrorCode.PERMISSION_DENIED) return; throw absent; }
        if (!"gateway".equals(bind.callerService()) || !"customer-service".equals(bind.audience()) || !method.equals(bind.method())
                || !bind.query().isEmpty() || !path.equals(bind.originalPath()) || !path.equals(bind.targetPath())) return;
        var source=jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer_hr_creation_coverage WHERE item_kind=? AND resource_id=? AND company_id=?
                   AND operation_actor_id=? AND asset_owner_at_create=? AND original_store_id=?
                   AND ingress_digest IS NOT NULL AND source_primary_digest IS NOT NULL AND source_secondary_digest IS NOT NULL
                """,Integer.class,kind,resource,company,actor,actor,store);
        if (!Integer.valueOf(1).equals(source)) return;
        var events=jdbc.query("""
                SELECT event_id,before_owner,before_broker,before_deleted,before_status,after_owner,after_broker,after_deleted,after_status,edge
                FROM customer_hr_lifecycle_event WHERE item_kind=? AND resource_id=? ORDER BY event_id DESC LIMIT 1
                """,(r,n)->new Event(r.getLong(1),r.getObject(2,Long.class),r.getObject(3,Long.class),r.getObject(4,Integer.class),r.getString(5),
                r.getObject(6,Long.class),r.getObject(7,Long.class),r.getObject(8,Integer.class),r.getString(9),r.getString(10)),kind,resource);
        if (events.size()!=1) return;
        var event=events.get(0);
        String signed=AuthzCanonicalHash.signedResponseHash(auth);
        if (!"CHANGED".equals(event.edge()) || !Long.valueOf(actor).equals(event.beforeOwner()) || !Long.valueOf(actor).equals(event.afterOwner())
                || !broker.equals(event.beforeBroker()) || !broker.equals(event.afterBroker()) || !Integer.valueOf(0).equals(event.beforeDeleted())) return;
        if (from==null) {
            if (!Integer.valueOf(1).equals(event.afterDeleted()) || event.beforeStatus()!=null || event.afterStatus()!=null) return;
        } else {
            if (!Integer.valueOf(0).equals(event.afterDeleted()) || !from.equals(event.beforeStatus()) || !"CLOSED".equals(event.afterStatus())) return;
            // 原 2450 独立写证与本次 CLOSE 同事务；本事件号、原状态及此请求双摘要不能借历史回执。
            var status=jdbc.query("""
                    SELECT status_before,status_after,ingress_body_sha256,signed_scope_sha256 FROM customer_inquiry_status_origin
                    WHERE inquiry_id=? AND company_id=? AND actor_user_id=? AND responsible_broker_id=? AND action_code='OWNER_STATUS_UPDATE'
                    """,(r,n)->"CLOSED".equals(r.getString(2)) && from.equals(r.getString(1)) && bind.bodyHash().equals(r.getString(3))
                    && signed.equals(r.getString(4)),resource,company,actor,broker).stream().filter(Boolean::booleanValue).count();
            if (status!=1) return;
        }
        if (jdbc.update("""
                INSERT INTO customer_hr_lifecycle_terminal(event_id,item_kind,resource_id,company_id,original_store_id,actor_user_id,
                   broker_id,ingress_body_digest,signed_scope_digest) VALUES (?,?,?,?,?,?,?,?,?)
                """,event.id(),kind,resource,company,store,actor,broker,bind.bodyHash(),signed)!=1) throw conflict();
    }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private record Event(long id,Long beforeOwner,Long beforeBroker,Integer beforeDeleted,String beforeStatus,
                         Long afterOwner,Long afterBroker,Integer afterDeleted,String afterStatus,String edge) { }
}
