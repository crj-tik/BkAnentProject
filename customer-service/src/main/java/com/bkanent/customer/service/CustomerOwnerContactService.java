package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.ListingOwnerContactReadRequest;
import com.bkanent.common.rpc.ListingOwnerContactReadReply;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

/** 真实关联房源共同资料：原 source/Person 身份不改，校正只追加明确的共享联系事实与审计。 */
@Service
public class CustomerOwnerContactService {
    private final JdbcTemplate jdbc;
    private final ListingInquiryVerifyClient listings;
    private final CustomerIdentityAttestationService identities;
    private CustomerHrCaseBusinessFence caseFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindCaseFence(CustomerHrCaseBusinessFence actual){caseFence=actual;}
    public CustomerOwnerContactService(JdbcTemplate jdbc,ListingInquiryVerifyClient listings,CustomerIdentityAttestationService identities){
        this.jdbc=jdbc;this.listings=listings;this.identities=identities;
    }

    public record ListingView(String listingId,String version,String title,String status) {}
    public record View(String listingId,String bindingRef,String personVersion,String verifiedName,String contactStatus,
                       String mobile,String wechatNo,boolean canCorrect,List<ListingView> myListings) {}
    public record Command(String requestId,long expectedPersonVersion,String bindingRef,String mobile,String wechatNo) {}
    public record Receipt(String requestId,String listingId,String bindingRef,String priorPersonVersion,String personVersion,String recordedAt) {}
    private record Source(String person,long id,Long owner,Long broker) {}
    private record Contact(String mobile,String wechat) {}
    private record Target(Source source,ListingOwnerContactReadReply proof,String binding,long version) {}
    private record OldReceipt(String digest,String person,long source,long listing,String binding,long prior,long version,long at) {}

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public View read(long listingId){
        var target=target(listingId,false);
        var contact=contact(target.source().person(),false);
        return new View(Long.toString(listingId),target.binding(),Long.toString(target.version()),
                identities.verifiedNameForPerson(target.source().person()),contact==null?"UNCONFIRMED":"CONFIRMED",
                contact==null?null:contact.mobile(),contact==null?null:contact.wechat(),target.proof().canCorrect(),
                target.proof().owned().stream().map(x->new ListingView(Long.toString(x.listingId()),Long.toString(x.version()),x.title(),x.status())).toList());
    }

    @Transactional(rollbackFor=Exception.class)
    public Receipt correct(long listingId,Command command){
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation(ListingOwnerContactReadRequest.ALL)?
                ListingOwnerContactReadRequest.ALL:ListingOwnerContactReadRequest.OWN);
        if(caseFence!=null)caseFence.lockNativeAdmission();
        if(command==null||command.requestId()==null||!command.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                ||command.expectedPersonVersion()<1||command.bindingRef()==null||!command.bindingRef().matches("[0-9a-f]{64}"))throw invalid();
        String mobile=normalize(command.mobile(),32),wechat=normalize(command.wechatNo(),64);
        if(mobile==null&&wechat==null)throw invalid();
        var target=target(listingId,true);
        if(!target.binding().equals(command.bindingRef()))throw conflict();
        if(!target.proof().canCorrect())throw denied();
        long actor=AuthzRequestScope.actorId();
        String person=target.source().person(),digest=commandHash(listingId,command,mobile,wechat);
        // 同原键仅在实际当前读写关系仍有效时返回旧回执；换原源/人员/参数绝不写另一人。
        var replay=jdbc.query("""
                SELECT command_digest,person_id,source_profile_id,listing_id,binding_ref,prior_version,resulting_version,recorded_ms
                FROM customer_person_shared_contact_change WHERE actor_user_id=? AND request_id=? FOR UPDATE
                """,(r,n)->new OldReceipt(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getString(5),
                        r.getLong(6),r.getLong(7),r.getLong(8)),actor,command.requestId());
        if(!replay.isEmpty()){
            var old=replay.get(0);
            if(replay.size()!=1||!digest.equals(old.digest())||!person.equals(old.person())||target.source().id()!=old.source()
                    ||listingId!=old.listing()||!target.binding().equals(old.binding()))throw conflict();
            requireLive(target.proof());
            return receipt(command.requestId(),listingId,old.binding(),old.prior(),old.version(),old.at());
        }
        if(target.version()!=command.expectedPersonVersion())throw conflict();
        var prior=contact(person,true);
        long version=Math.addExact(target.version(),1),at=System.currentTimeMillis();
        requireLive(target.proof());
        // 同 Person 的现行版本单点 CAS；不改原证件、姓名、原源联系电话、角色或首次归属。
        if(jdbc.update("UPDATE customer_person SET person_version=? WHERE person_id=? AND person_version=?",version,person,target.version())!=1)
            throw conflict();
        if(prior==null){
            jdbc.update("INSERT INTO customer_person_shared_contact(person_id,mobile,wechat_no,confirmed_version,confirmed_by_user_id,confirmed_ms) VALUES (?,?,?,?,?,?)",
                    person,mobile,wechat,version,actor,at);
        }else if(jdbc.update("""
                UPDATE customer_person_shared_contact SET mobile=?,wechat_no=?,confirmed_version=?,confirmed_by_user_id=?,confirmed_ms=?
                WHERE person_id=?
                """,mobile,wechat,version,actor,at,person)!=1)throw conflict();
        var ctx=AuthzRequestScope.requireCurrent().context();
        jdbc.update("""
                INSERT INTO customer_person_shared_contact_change(actor_user_id,request_id,command_digest,person_id,source_profile_id,
                    listing_id,listing_version,company_id,binding_ref,permission_revision,prior_version,resulting_version,
                    prior_confirmed,prior_mobile,prior_wechat_no,new_mobile,new_wechat_no,recorded_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,actor,command.requestId(),digest,person,target.source().id(),listingId,target.proof().version(),
                target.proof().companyId(),target.binding(),ctx.permissionRevision(),target.version(),version,prior!=null,
                prior==null?null:prior.mobile(),prior==null?null:prior.wechat(),mobile,wechat,at);
        requireLive(target.proof());
        return receipt(command.requestId(),listingId,target.binding(),target.version(),version,at);
    }

    private Target target(long listingId,boolean write){
        if(listingId<=0)throw invalid();
        // 第一阶段只核实际当前房源及其内部原 OWNER 源，用户不能选择 personId/sourceId。
        var first=listings.readOwnerContact(listingId,List.of(),write);
        long company=first.companyId();
        var current=source(first.sourceId(),company,write);
        if(caseFence!=null&&!caseFence.visibleProfile(current.id(),current.owner(),current.broker()))throw denied();
        var versions=jdbc.queryForList("SELECT person_version FROM customer_person WHERE person_id=?"+(write?" FOR UPDATE":""),Long.class,current.person());
        if(versions.size()!=1||versions.get(0)<1)throw unavailable();
        // 只有实际 Person 已关联的 OWNER 源可供 Listing 检索，跨人/买方源不进入候选。
        var candidates=jdbc.queryForList("""
                SELECT s.profile_id FROM customer_person_source s JOIN customer_profile p ON p.id=s.profile_id AND p.deleted=0
                WHERE s.person_id=? AND s.role_code='OWNER' AND p.profile_type='OWNER' ORDER BY s.profile_id LIMIT 201
                """,Long.class,current.person());
        if(candidates.isEmpty()||candidates.size()>200||!candidates.contains(current.id()))throw unavailable();
        for(long id:candidates){
            var candidate=source(id,company,false);
            if(!candidate.person().equals(current.person()))throw conflict();
        }
        // 第二次短时签名真源必须与同一实际房源绑定/经办/版本一致；不信任前端的房源来源字段。
        var second=listings.readOwnerContact(listingId,candidates,write);
        if(first.listingId()!=second.listingId()||first.version()!=second.version()||first.sourceId()!=second.sourceId()
                ||first.companyId()!=second.companyId()||first.currentActor()!=second.currentActor()||first.currentBroker()!=second.currentBroker()
                ||first.own()!=second.own()||first.canCorrect()!=second.canCorrect())throw conflict();
        if(second.own()&&second.owned().stream().noneMatch(x->x.listingId()==listingId&&x.version()==second.version()))throw conflict();
        requireLive(second);
        return new Target(current,second,binding(listingId,current,company),versions.get(0));
    }

    private Source source(long id,long company,boolean lock){
        var rows=jdbc.query("""
                SELECT s.person_id,p.id,p.owner_user_id,p.broker_id FROM customer_profile p
                JOIN customer_person_source s ON s.profile_id=p.id AND s.role_code='OWNER'
                JOIN customer_person_role m ON m.person_id=s.person_id AND m.role_code='OWNER'
                JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code='OWNER' AND r.role_version>=1
                AND (r.owner_user_id=p.owner_user_id OR (r.owner_user_id IS NULL AND p.owner_user_id IS NULL))
                AND (r.broker_id=p.broker_id OR (r.broker_id IS NULL AND p.broker_id IS NULL))
                WHERE p.id=? AND p.profile_type='OWNER' AND p.deleted=0
                AND (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1
                """+(lock?" FOR UPDATE":""),(r,n)->new Source(r.getString(1),r.getLong(2),r.getObject(3,Long.class),r.getObject(4,Long.class)),id);
        if(rows.size()!=1)throw denied();
        var companies=jdbc.queryForList("""
                SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=?
                UNION SELECT company_id FROM customer_profile_original_store WHERE profile_id=?
                """,Long.class,id,id);
        if(companies.size()!=1||companies.get(0)!=company)throw denied(); // 未知原公司绝不从现经办推测。
        return rows.get(0);
    }

    private Contact contact(String person,boolean lock){
        var records=jdbc.query("SELECT mobile,wechat_no FROM customer_person_shared_contact WHERE person_id=?"+(lock?" FOR UPDATE":""),
                (r,n)->new Contact(r.getString(1),r.getString(2)),person);
        if(records.size()>1)throw unavailable();
        return records.isEmpty()?null:records.get(0);
    }

    private static Receipt receipt(String key,long listing,String binding,long prior,long version,long at){
        return new Receipt(key,Long.toString(listing),binding,Long.toString(prior),Long.toString(version),Instant.ofEpochMilli(at).toString());
    }
    private static void requireLive(ListingOwnerContactReadReply actual){
        AuthzRequestScope.requireCurrent();
        if(actual.proof()==null||Instant.now().getEpochSecond()>=actual.proof().expiresAtEpochSecond())
            throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private static String normalize(String value,int limit){
        if(value==null)return null;
        if(value.codePoints().anyMatch(Character::isISOControl))throw invalid();
        String normalized=value.strip();if(normalized.isEmpty())return null;
        if(normalized.length()>limit)throw invalid();return normalized;
    }
    private static String binding(long listing,Source source,long company){
        return AuthzCanonicalHash.bodyHash(("owner-contact-binding:v1|"+listing+"|"+source.id()+"|"+source.person()+"|"+company).getBytes(StandardCharsets.UTF_8));
    }
    private static String commandHash(long listing,Command cmd,String mobile,String wechat){
        return AuthzCanonicalHash.bodyHash(("owner-contact-command:v1|"+listing+"|"+cmd.expectedPersonVersion()+"|"+cmd.bindingRef()
                +"|"+field(mobile)+"|"+field(wechat)).getBytes(StandardCharsets.UTF_8));
    }
    private static String field(String value){return value==null?"-1:":value.length()+":"+value;}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
