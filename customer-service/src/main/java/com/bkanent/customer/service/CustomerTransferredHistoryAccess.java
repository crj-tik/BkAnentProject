package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import java.util.List;
import java.util.HashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 正式全域交接后的只读业务来源门禁。不从独立楼盘关系或管理员身份扩大原档范围。 */
@Component
public final class CustomerTransferredHistoryAccess {
    public enum Action { DEMANDS, MATCHES }
    public record Stamp(long source,long company,long actor,long broker,long roleVersion,List<String> completedHops) {}
    private final JdbcTemplate jdbc;
    private CustomerHrCaseBusinessFence fence;
    public CustomerTransferredHistoryAccess(JdbcTemplate jdbc){this.jdbc=jdbc;}
    @Autowired(required=false)
    void bindFence(CustomerHrCaseBusinessFence fence){this.fence=fence;}
    private record Current(long actor,long broker,long version){}
    private record Origin(long company,long actor,long broker){}

    public Stamp requireProfile(long source,Action action){
        if(source<=0||action==null)throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var context=AuthzRequestScope.requireCurrent().context();
        if(action==Action.DEMANDS){
            AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.read.all")?"customer.read.all":"customer.read");
        }else{
            AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
            AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        }
        if(context.companyId()==null||context.companyId()<=0||fence==null)throw denied();
        long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        if(broker<=0)throw denied();
        var current=jdbc.query("""
            SELECT p.owner_user_id,p.broker_id,r.role_version
            FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code='CUSTOMER'
                AND r.owner_user_id=p.owner_user_id AND r.broker_id=p.broker_id
            WHERE p.id=? AND p.deleted=0 AND p.profile_type='CUSTOMER' AND r.role_version>=1
                AND (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1
            """,(rs,n)->new Current(rs.getLong(1),rs.getLong(2),rs.getLong(3)),source);
        if(current.size()!=1||current.get(0).actor()!=actor||current.get(0).broker()!=broker)throw denied();
        var origins=jdbc.query("""
            SELECT company_id,actor_user_id,responsible_broker_id FROM customer_profile_creation_origin WHERE profile_id=?
            UNION SELECT company_id,initial_owner_user_id,initial_broker_id FROM customer_profile_original_store
                WHERE profile_id=? AND profile_type='CUSTOMER'
            """,(rs,n)->new Origin(rs.getLong(1),rs.getLong(2),rs.getLong(3)),source,source);
        if(origins.size()!=1||origins.get(0).company()!=context.companyId())throw denied();
        var origin=origins.get(0);
        // 必须有原中央四域完整生效的 PROFILE 边；本地经办变更、待审核或 PROJECT 边均不是原档交接。
        var hops=fence.completedResponsibility("PROFILE",source,new HashMap<>());
        if(hops.isEmpty()||!CustomerHrCompletedLineage.matches(hops,
                new CustomerHrCompletedLineage.Party(origin.actor(),origin.broker()),new CustomerHrCompletedLineage.Party(actor,broker)))
            throw denied();
        AuthzRequestScope.requireCurrent();
        return new Stamp(source,origin.company(),actor,broker,current.get(0).version(),hops.stream().map(CustomerHrCompletedLineage.Hop::digest).toList());
    }
    public void requireUnchanged(Stamp expected,Action action){
        // 响应前复查当前签名权限和已完成链，不允许交接竞态继续输出旧授权结果。
        if(!expected.equals(requireProfile(expected.source(),action)))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
