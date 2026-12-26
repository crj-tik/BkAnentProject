package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.HrHandoffIngress;
import com.bkanent.common.authz.RequestBinding;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 真实新增事务的前向来源；没有可信原件就只登记待核线索。不生成整案凭证。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name="handoff.hr-rehearsal.customer-creation-coverage-enabled",havingValue="true")
public final class CustomerHrCreationCoverage {
    private final JdbcTemplate jdbc;
    private CustomerHrCaseBusinessFence completed;
    @org.springframework.beans.factory.annotation.Autowired
    void completedResponsibility(org.springframework.beans.factory.ObjectProvider<CustomerHrCaseBusinessFence> source) {
        completed=source.getIfAvailable();
    }

    public CustomerHrCreationCoverage(JdbcTemplate jdbc,Environment environment) {
        if (!"127.0.0.1".equals(environment.getProperty("server.address")))
            throw new IllegalStateException("客户新增来源账只允许显式隔离回环");
        this.jdbc=Objects.requireNonNull(jdbc);
    }

    public void profile(long profile) {
        requireWrite();
        var frame=frame("/customers","customer.create");
        var found=jdbc.query("""
                SELECT p.owner_user_id,p.broker_id,p.deleted,p.profile_type,o.company_id,o.store_org_id,
                    o.initial_owner_user_id,o.initial_broker_id,o.profile_type,o.ingress_binding_sha256,o.signed_scope_sha256
                FROM customer_profile p LEFT JOIN customer_profile_original_store o ON o.profile_id=p.id
                WHERE p.id=?
                """,(r,n)->new ProfileSource(r.getObject(1,Long.class),r.getObject(2,Long.class),r.getInt(3),r.getString(4),
                  r.getObject(5,Long.class),r.getObject(6,Long.class),r.getObject(7,Long.class),r.getObject(8,Long.class),
                  r.getString(9),r.getString(10),r.getString(11)),profile);
        if (found.size()!=1) throw conflict();
        var x=found.get(0);
        boolean exact=frame.qualified() && x.deleted()==0 && ("CUSTOMER".equals(x.type()) || "OWNER".equals(x.type())) && x.type().equals(x.originType())
                && Objects.equals(x.owner(),frame.actor()) && Objects.equals(x.broker(),frame.broker())
                && Objects.equals(x.company(),frame.company()) && Objects.equals(x.store(),frame.orgStore())
                && Objects.equals(x.initialOwner(),frame.actor()) && Objects.equals(x.initialBroker(),frame.broker())
                && Objects.equals(x.ingress(),frame.ingress()) && Objects.equals(x.signedScope(),frame.signedScope());
        append("PROFILE",profile,profile,null,frame,x.owner(),exact?x.store():null,exact?x.ingress():null,exact?x.signedScope():null);
    }

    public void inquiry(long profile,long inquiry,String requestId,byte[] requestHash) {
        requireWrite();
        var frame=frame("/customers/"+profile+"/inquiries","customer.inquiry.write.own");
        var found=jdbc.query("""
                SELECT p.owner_user_id AS profile_owner,p.broker_id AS profile_broker,p.deleted AS profile_deleted,
                  p.profile_type,a.initial_owner_user_id,a.initial_broker_id,a.company_id AS asset_company,a.store_org_id AS asset_store,
                  EXISTS(SELECT 1 FROM customer_hr_creation_coverage c WHERE c.item_kind='PROFILE' AND c.resource_id=p.id
                    AND c.profile_id=p.id AND c.company_id=a.company_id AND c.original_store_id=a.store_org_id
                    AND c.operation_actor_id=a.initial_owner_user_id AND c.asset_owner_at_create=a.initial_owner_user_id
                    AND c.ingress_digest=a.ingress_binding_sha256 AND c.source_primary_digest=a.ingress_binding_sha256
                    AND c.source_secondary_digest=a.signed_scope_sha256) AS exact_original_profile,
                  i.owner_user_id AS inquiry_owner,i.broker_id AS inquiry_broker,i.deleted AS inquiry_deleted,i.status,i.listing_id AS inquiry_listing,
                  i.checked_listing_version,o.company_id AS origin_company,o.actor_user_id,o.broker_id AS origin_broker,
                  o.listing_id AS origin_listing,o.listing_version AS origin_listing_version,o.current_store_org_id,
                  o.command_id,o.command_digest,o.receipt_digest,o.ingress_body_hash,
                  r.operation,r.request_id,r.request_hash,r.status AS receipt_status
                FROM customer_listing_inquiry i JOIN customer_profile p ON p.id=i.customer_id
                LEFT JOIN customer_profile_original_store a ON a.profile_id=p.id
                LEFT JOIN customer_inquiry_day_store_origin o ON o.inquiry_id=i.id
                LEFT JOIN customer_inquiry_command_receipt r ON r.actor_user_id=i.owner_user_id AND r.inquiry_id=i.id
                    AND r.operation='customer.inquiry.create' AND r.request_id=o.command_id
                WHERE i.id=? AND p.id=?
                """,(r,n)->new InquirySource(r.getObject("profile_owner",Long.class),r.getObject("asset_store",Long.class),
                        r.getString("command_digest"),r.getString("receipt_digest"),matchesInquiry(r,frame,requestId,requestHash,profile)),inquiry,profile);
        if (found.size()!=1) throw conflict();
        var x=found.get(0);
        // 归属店来自档案原件；只有签过的真正办理店一致才给前向正证，不看 attributed_*。
        append("INQUIRY",inquiry,profile,inquiry,frame,x.owner(),x.exact()?x.store():null,x.exact()?x.primary():null,x.exact()?x.secondary():null);
    }

    private boolean matchesInquiry(ResultSet r,Frame frame,String requestId,byte[] requestHash,long profile) throws SQLException {
        if (!frame.qualified() || requestId==null || requestHash==null || requestHash.length!=32) return false;
        return r.getInt("profile_deleted")==0 && "CUSTOMER".equals(r.getString("profile_type"))
            && r.getInt("inquiry_deleted")==0 && "OPEN".equals(r.getString("status"))
            && same(r,"profile_owner",frame.actor()) && same(r,"inquiry_owner",frame.actor()) && same(r,"actor_user_id",frame.actor())

            && same(r,"profile_broker",frame.broker()) && same(r,"inquiry_broker",frame.broker()) && same(r,"origin_broker",frame.broker())
            && same(r,"asset_company",frame.company()) && same(r,"origin_company",frame.company())
            && same(r,"asset_store",frame.orgStore()) && same(r,"current_store_org_id",frame.orgStore())
            && r.getLong("inquiry_listing")>0 && r.getLong("inquiry_listing")==r.getLong("origin_listing")
            && r.getString("checked_listing_version")!=null && r.getString("checked_listing_version").equals(r.getString("origin_listing_version"))
            && requestId.equals(r.getString("command_id")) && requestId.equals(r.getString("request_id"))
            && "customer.inquiry.create".equals(r.getString("operation")) && "COMPLETED".equals(r.getString("receipt_status"))
            && r.getBytes("request_hash")!=null && MessageDigest.isEqual(requestHash,r.getBytes("request_hash"))
            && HexFormat.of().formatHex(requestHash).equals(r.getString("command_digest"))
            && frame.body().equals(r.getString("ingress_body_hash")) && sha(r.getString("receipt_digest"))
            && originalOrCurrentProfile(r,frame,profile);
    }
    private boolean originalOrCurrentProfile(ResultSet row,Frame frame,long profile) throws SQLException {
        if(same(row,"initial_owner_user_id",frame.actor())&&same(row,"initial_broker_id",frame.broker()))return true;
        // 新咨询仍由本次签名操作人创建，原档来源不改。无正式前案不能补认原档或新增正证。
        return completed!=null&&row.getBoolean("exact_original_profile")
                &&completed.sameCompletedHolder("PROFILE",profile,
                    new CustomerHrCompletedLineage.Party(row.getLong("initial_owner_user_id"),row.getLong("initial_broker_id")),
                    new CustomerHrCompletedLineage.Party(frame.actor(),frame.broker()));
    }

    private static boolean same(ResultSet row,String field,Long expected) throws SQLException {
        return expected!=null && expected.equals(row.getObject(field,Long.class));
    }

    private void append(String kind,long id,long profile,Long inquiry,Frame frame,Long owner,Long store,String first,String second) {
        // 档案对 2730 的请求绑定摘要，咨询对 2440 持久的原请求正文摘要。
        String ingress="PROFILE".equals(kind)?frame.ingress():frame.body();
        if (jdbc.update("""
                INSERT INTO customer_hr_creation_coverage(item_kind,resource_id,profile_id,inquiry_id,company_id,
                    operation_actor_id,asset_owner_at_create,original_store_id,ingress_digest,source_primary_digest,source_secondary_digest,recorded_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """,kind,id,profile,inquiry,frame.company(),frame.actor(),owner,store,ingress,first,second,Instant.now().toEpochMilli())!=1)
            throw conflict();
    }

    private static Frame frame(String path,String operation) {
        var auth=AuthzRequestScope.requireCurrent();
        long actor=AuthzRequestScope.actorId();
        Long company=positive(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY));
        Long broker=positive(AuthzRequestScope.businessIdentity("BROKER"));
        Long org=positive(auth.context().orgStoreId());
        RequestBinding binding=null;
        try { binding=AuthzRequestScope.requireOriginalIngress().binding(); }
        catch (AuthzException denied) { if (denied.code()!=AuthzErrorCode.PERMISSION_DENIED) throw denied; }
        boolean exactPath=binding!=null && binding.originalPath().equals(binding.targetPath())
                && (path.equals(binding.originalPath()) || ("/customers".equals(path)
                    && "/customers/registrations".equals(binding.originalPath())));
        boolean original=exactPath && "gateway".equals(binding.callerService()) && "customer-service".equals(binding.audience())
                && "POST".equals(binding.method()) && binding.query().isEmpty();
        boolean qualified=original && company!=null && broker!=null && org!=null && com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth)
                && AuthzRequestScope.hasOperation(operation);
        return new Frame(actor,company,broker,org,qualified,original?AuthzCanonicalHash.requestBindingHash(binding):null,
                original?AuthzCanonicalHash.signedResponseHash(auth):null,original?binding.bodyHash():null);
    }

    private void requireWrite() {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) throw conflict();
    }

    private static Long positive(Long n) { return n!=null && n>0?n:null; }
    private static boolean sha(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private record Frame(long actor,Long company,Long broker,Long orgStore,boolean qualified,String ingress,String signedScope,String body) { }
    private record ProfileSource(Long owner,Long broker,int deleted,String type,Long company,Long store,Long initialOwner,Long initialBroker,
                                 String originType,String ingress,String signedScope) { }
    private record InquirySource(Long owner,Long store,String primary,String secondary,boolean exact) { }
}
