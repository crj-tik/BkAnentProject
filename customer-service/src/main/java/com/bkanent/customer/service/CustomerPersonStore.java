package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.Objects;
import java.util.UUID;

/** 个人身份是原档关系，不是新的业务权限或全局负责人。 */
@Component
public class CustomerPersonStore {
    private final JdbcTemplate jdbc;
    public CustomerPersonStore(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    record Source(String provisional,String person,String role) {}
    record Role(String code,Long owner,Long broker) {}
    public record ReadSource(String person,String role) {}

    /** 只在读事务的真实当前源快照内核验；没有其它角色/来源授权不能因同人而读取。 */
    public java.util.Optional<ReadSource> visibleRoleSource(long profile,String expected) {
        var rows=jdbc.query("""
            SELECT UPPER(profile_type),owner_user_id,broker_id FROM customer_profile
            WHERE id=? AND deleted=0
            """,(r,n)->new Role(r.getString(1),r.getObject(2,Long.class),r.getObject(3,Long.class)),profile);
        if(rows.size()!=1 || !expected.equals(rows.get(0).code())) return java.util.Optional.empty();
        Role origin=rows.get(0);
        boolean own=origin.owner()!=null ? origin.owner()==AuthzRequestScope.actorId()
                : origin.broker()!=null && Objects.equals(origin.broker(),AuthzRequestScope.businessIdentity("BROKER"));
        if(!own && !AuthzRequestScope.hasOperation("customer.read.all")) return java.util.Optional.empty();
        // 跨负责人实际公司缺失、矛盾或不符不能以本人归属推定；保留已知原本人兼容。
        var companies=jdbc.queryForList("""
            SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=?
            UNION SELECT company_id FROM customer_profile_original_store WHERE profile_id=?
            """,Long.class,profile,profile);
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(companies.size()>1 || (companies.isEmpty() && !own)
                || (!companies.isEmpty() && (company==null || company<=0 || !Objects.equals(company,companies.get(0)))))
            return java.util.Optional.empty();
        var roles=jdbc.query("""
            SELECT role_code,owner_user_id,broker_id,role_version FROM customer_profile_role WHERE profile_id=?
            """,(r,n)->{
            if(r.getLong(4)<1) throw conflict();
            return new Role(r.getString(1),r.getObject(2,Long.class),r.getObject(3,Long.class));
        },profile);
        if(roles.size()!=1 || !origin.equals(roles.get(0))) throw conflict();
        var links=jdbc.query("""
            SELECT s.person_id,s.role_code FROM customer_person_source s
            JOIN customer_person_role m ON m.person_id=s.person_id AND m.role_code=s.role_code
            WHERE s.profile_id=? AND s.role_code=?
            """,(r,n)->new ReadSource(r.getString(1),r.getString(2)),profile,expected);
        // 真正的已授权原档没有可靠新身份关联时不把它当空资料或推测另一个人。
        if(links.size()!=1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return java.util.Optional.of(links.get(0));
    }

    java.util.List<Long> roleSourceIds(String person,String role) {
        return jdbc.queryForList("""
            SELECT s.profile_id FROM customer_person_source s JOIN customer_profile p ON p.id=s.profile_id AND p.deleted=0
            WHERE s.person_id=? AND s.role_code=? ORDER BY s.profile_id
            """,Long.class,person,role);
    }

    boolean singleSource(String person) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM customer_person_source WHERE person_id=?",Integer.class,person)==1;
    }

    Role currentRole(long profile,String expected) {
        // 与当前已锁源档和实际独立角色真源对账，不采用预检开启的旧一致性读快照。
        var sources=jdbc.query("""
            SELECT profile_type,owner_user_id,broker_id FROM customer_profile
            WHERE id=? AND deleted=0 FOR UPDATE
            """,(r,n)->new Role(r.getString(1),r.getObject(2,Long.class),r.getObject(3,Long.class)),profile);
        var roles=jdbc.query("""
            SELECT role_code,owner_user_id,broker_id,role_version FROM customer_profile_role
            WHERE profile_id=? FOR UPDATE
            """,(r,n)->{
            if(r.getLong(4)<1) throw conflict();
            return new Role(r.getString(1),r.getObject(2,Long.class),r.getObject(3,Long.class));
        },profile);
        if(sources.size()!=1 || roles.size()!=1 || !expected.equals(sources.get(0).code())
                || !sources.get(0).equals(roles.get(0))) throw conflict();
        return roles.get(0);
    }

    Role requireOwnSource(long profile,String role) {
        var current=currentRole(profile,role);
        if(!Objects.equals(current.owner(),AuthzRequestScope.actorId())
                || !Objects.equals(current.broker(),AuthzRequestScope.requireBrokerIdentity())) throw denied();
        requireCompany(profile,false);
        return current;
    }

    void requireSameCompany(long source,long target,Role targetRole) {
        boolean other=!Objects.equals(targetRole.owner(),AuthzRequestScope.actorId());
        requireCompany(source,other);
        requireCompany(target,other);
    }

    private void requireCompany(long profile,boolean required) {
        // 两份独立原事实使用当前读，并按公司去重；缺失或矛盾不从当前经纪关系猜测。
        var origins=new java.util.HashSet<Long>(jdbc.queryForList(
                "SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=? FOR UPDATE",Long.class,profile));
        origins.addAll(jdbc.queryForList(
                "SELECT company_id FROM customer_profile_original_store WHERE profile_id=? FOR UPDATE",Long.class,profile));
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        // 跨经纪归档只追加本人源的身份关联，原公司两侧都必须真实可证。
        if(origins.size()>1 || (origins.isEmpty() && required)
                || (!origins.isEmpty() && (company==null || company<=0 || !origins.contains(company)))) throw conflict();
    }

    public void initialize(long id,String role) { ensure(id,role); }

    Source ensure(long profile,String role) {
        // 调用方已持源档锁或正在同一事务内创建源档；旧源只保留观察到的基础资料。
        var current=jdbc.query("""
            SELECT provisional_person_id,person_id,role_code FROM customer_person_source WHERE profile_id=? FOR UPDATE
            """,(r,n)->new Source(r.getString(1),r.getString(2),r.getString(3)),profile);
        if(current.isEmpty()) {
            String person=UUID.randomUUID().toString();
            if(jdbc.update("""
                INSERT INTO customer_person(person_id,anchor_profile_id,name,mobile,wechat_no,gender,observed_ms)
                SELECT ?,id,name,mobile,wechat_no,gender,? FROM customer_profile WHERE id=? AND profile_type=? AND deleted=0
                """,person,System.currentTimeMillis(),profile,role)!=1) throw conflict();
            jdbc.update("INSERT INTO customer_person_source(profile_id,provisional_person_id,person_id,role_code) VALUES (?,?,?,?)",
                    profile,person,person,role);
            return new Source(person,person,role);
        }
        if(current.size()!=1 || !role.equals(current.get(0).role())) throw conflict();
        return current.get(0);
    }

    public void syncUnsharedBasics(long profile,String role) {
        Source source=ensure(profile,role);
        // 已关联多源的共享联系资料不通过原档更新覆盖；共享校正动作归1.9。
        if(!source.person().equals(source.provisional())) return;
        var related=jdbc.queryForList("SELECT profile_id FROM customer_person_source WHERE person_id=? FOR UPDATE",Long.class,source.person());
        if(related.size()!=1 || related.get(0)!=profile) return;
        jdbc.update("""
            UPDATE customer_person SET name=(SELECT name FROM customer_profile WHERE id=?),
              mobile=(SELECT mobile FROM customer_profile WHERE id=?),wechat_no=(SELECT wechat_no FROM customer_profile WHERE id=?),
              gender=(SELECT gender FROM customer_profile WHERE id=?),person_version=person_version+1
            WHERE person_id=? AND anchor_profile_id=?
            """,profile,profile,profile,profile,source.person(),profile);
    }

    void refuseArchivedProofChange(long profile,String role) {
        Source source=ensure(profile,role);
        if(!source.person().equals(source.provisional())) throw conflict();
    }

    void recordCanonical(long profile,String role,String proof) {
        Source source=ensure(profile,role);
        if(!source.person().equals(source.provisional())) throw conflict();
        var existing=jdbc.queryForList("SELECT canonical_profile_id FROM customer_person_identity WHERE person_id=? FOR UPDATE",Long.class,source.person());
        if(existing.isEmpty()) {
            jdbc.update("INSERT INTO customer_person_identity(person_id,canonical_profile_id,current_attestation_id) VALUES (?,?,?)",source.person(),profile,proof);
        } else if(existing.size()==1 && existing.get(0)==profile) {
            jdbc.update("UPDATE customer_person_identity SET current_attestation_id=? WHERE person_id=? AND canonical_profile_id=?",proof,source.person(),profile);
        } else throw conflict();
        // 只有已真实验明的主体姓名才修正人员主档姓名；共享联系方式不在此更新。
        jdbc.update("""
            UPDATE customer_person SET name=(SELECT name FROM customer_profile WHERE id=?),person_version=person_version+1
            WHERE person_id=? AND name<>(SELECT name FROM customer_profile WHERE id=?)
            """,profile,source.person(),profile);
    }

    void archiveOwnSource(long profile,String role,long target,String targetRole,String proof) {
        Source from=ensure(profile,role);
        recordCanonical(target,targetRole,proof);
        Source to=ensure(target,targetRole);
        if(from.person().equals(to.person())) return;
        if(!from.person().equals(from.provisional())
            || !jdbc.queryForList("SELECT canonical_profile_id FROM customer_person_identity WHERE person_id=? FOR UPDATE",Long.class,from.person()).isEmpty()) throw conflict();
        // 保留暂定人、源档、原角色、原业务编号和原经办；只追加不可覆盖的身份归档。
        if(jdbc.update("""
            UPDATE customer_person_source SET person_id=?,archived_by_user_id=?,archived_ms=?,archive_attestation_id=?
            WHERE profile_id=? AND person_id=provisional_person_id AND person_id=? AND archived_ms IS NULL
            """,to.person(),AuthzRequestScope.actorId(),System.currentTimeMillis(),proof,profile,from.person())!=1) throw conflict();
    }

    static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
