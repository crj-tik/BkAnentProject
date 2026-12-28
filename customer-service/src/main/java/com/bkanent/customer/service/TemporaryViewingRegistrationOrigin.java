package com.bkanent.customer.service;
import com.bkanent.common.authz.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
/** 新临客实看逐套冻结原签入来源，原事务失败时证据同时回滚。 */
@Component
final class TemporaryViewingRegistrationOrigin {
    private final JdbcTemplate jdbc;
    TemporaryViewingRegistrationOrigin(JdbcTemplate jdbc){this.jdbc=jdbc;}
    void record(String trip,String buyer,long actor,long broker,long listing,long version,long occurred,long recorded,byte[] digest){
        var current=AuthzRequestScope.requireCurrent();
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(company==null||company<=0)return;
        final RequestBinding binding;
        try{binding=AuthzRequestScope.requireOriginalIngress().binding();}
        catch(AuthzException denied){if(denied.code()==AuthzErrorCode.PERMISSION_DENIED)return;throw denied;}
        String path="/customers/temporary-buyers/"+buyer+"/actual-viewings";
        if(!"gateway".equals(binding.callerService())||!"customer-service".equals(binding.audience())
                ||!"POST".equals(binding.method())||!path.equals(binding.targetPath())||!path.equals(binding.originalPath())
                ||!binding.query().isEmpty())return;
        AuthzRequestScope.requireOperation(CustomerActualViewingService.WRITE);
        if(actor!=AuthzRequestScope.actorId()||broker!=AuthzRequestScope.requireBrokerIdentity())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        jdbc.update("""
            INSERT INTO customer_temporary_viewing_registration_origin(trip_id,listing_id,temporary_buyer_ref,
              company_id,actor_user_id,broker_id,listing_version,occurred_ms,recorded_ms,request_digest,ingress_body_sha256,signed_scope_sha256)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """,trip,listing,buyer,company,actor,broker,version,occurred,recorded,digest,binding.bodyHash(),AuthzCanonicalHash.signedResponseHash(current));
    }
}
